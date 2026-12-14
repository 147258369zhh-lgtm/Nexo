package io.github.mangi.nexo.ui.components

import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.CatalogCapability
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.catalogAcceptsChat
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isMagpieModelCompatible
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.data.repository.normalizeGatewayDisplayName
import io.github.mangi.nexo.fork.meeting.MeetingModelOption
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.model.AgentModelProviderGroupUi
import io.github.mangi.nexo.ui.model.formatCompactTokenCount
import io.github.zhh_lgtm.nexo.ui.foundation.ModelSearchQuery
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoSettingsCard as SettingsCard

@Immutable
internal data class UnifiedModelPickerItem(
    val id: String,
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int? = null,
    val supportsTools: Boolean = false,
    val supportsVision: Boolean = false,
    val supportsReasoning: Boolean = false,
    val health: ModelHealthRecord? = null,
    val upstreamProviderId: String? = null,
    val upstreamProviderName: String? = null,
    val upstreamAccountCount: Int? = null,
)

@Immutable
internal data class UnifiedModelPickerGroup(
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    @DrawableRes val providerLogoRes: Int? = null,
    val models: List<UnifiedModelPickerItem>,
    val balanceBadge: String? = null,
)

@Immutable
internal data class UnifiedModelSpecialOption(
    val title: String,
    val subtitle: String? = null,
    val selected: Boolean,
    val icon: ImageVector = Icons.Rounded.AutoAwesome,
    val onClick: () -> Unit,
)

/**
 * Single canonical strict-sync catalog filter for every model picker across the app.
 *
 * Guarantees ZERO disabled providers, ZERO unconfigured API keys, ZERO disabled models,
 * and ZERO non-chat models (unless a caller supplies a custom capability predicate).
 */
internal object UnifiedModelPickerCatalog {
    fun filterUsableGroups(
        providers: List<ProviderSetting>,
        health: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
        credentialReady: (ProviderSetting) -> Boolean = { true },
        modelFilter: (Model) -> Boolean = { it.catalogAcceptsChat() },
    ): List<UnifiedModelPickerGroup> = providers
        .asSequence()
        .filter { provider ->
            provider.isEnabled &&
                (provider.authMode == ProviderAuthModes.API_KEY || ProviderAuthModes.isOAuth(provider.authMode)) &&
                provider.hasUsableConnection() &&
                credentialReady(provider)
        }
        .sortedBy(ProviderSetting::sortOrder)
        .mapNotNull { provider ->
            val sourceType = ProviderSourceRegistry.resolve(provider)
            val logoRes = providerBrandLogoRes(provider)
            val providerName = normalizeGatewayDisplayName(provider.id, "", provider.name)
            val models = provider.models
                .asSequence()
                .filter { model -> model.isEnabled && provider.isMagpieModelCompatible(model) && modelFilter(model) }
                .sortedBy(Model::sortOrder)
                .distinctBy(Model::id)
                .map { model ->
                    val showUpstream = provider.usesMagpieGateway || provider.usesEmbeddedMagpie || !model.upstreamProviderName.isNullOrBlank()
                    val resolvedUpstreamName = if (showUpstream) {
                        model.upstreamDisplayLabel()
                    } else {
                        model.externalRelayUpstreamLabel(providerName)
                    }
                    UnifiedModelPickerItem(
                        id = model.id, providerId = provider.id, providerName = providerName,
                        providerSourceType = sourceType, modelId = model.modelId,
                        displayName = model.displayName.ifBlank { model.modelId },
                        contextWindow = model.effectiveContextWindow ?: model.contextWindow,
                        supportsTools = model.supportsTools, supportsVision = model.supportsVision,
                        supportsReasoning = model.supportsReasoning,
                        health = health[ModelHealthKey(provider.id, model.id)]?.takeIf { it.wireModelId == model.modelId },
                        upstreamProviderId = if (resolvedUpstreamName != null) model.effectiveUpstreamProviderId else null,
                        upstreamProviderName = resolvedUpstreamName,
                        upstreamAccountCount = if (showUpstream) model.upstreamAccountCount else null,
                    )
                }.toList()
            models.takeIf(List<*>::isNotEmpty)?.let {
                UnifiedModelPickerGroup(provider.id, providerName, sourceType, logoRes, it)
            }
        }
        .toList()

    fun filterByQuery(
        groups: List<UnifiedModelPickerGroup>,
        query: String,
    ): List<UnifiedModelPickerGroup> {
        val search = ModelSearchQuery(query)
        if (search.isEmpty) return groups
        return groups.mapNotNull { group ->
            val matched = group.models.filter { item ->
                search.matches(
                    item.displayName,
                    item.modelId,
                    group.providerName,
                    item.upstreamProviderName.orEmpty(),
                    item.upstreamProviderId.orEmpty(),
                )
            }
            matched.takeIf(List<*>::isNotEmpty)?.let { group.copy(models = it) }
        }
    }

    fun fromAgentPickerGroups(groups: List<AgentModelProviderGroupUi>): List<UnifiedModelPickerGroup> =
        groups.mapNotNull { group ->
            val providerName = normalizeGatewayDisplayName(group.providerId, group.providerSourceType, group.providerName)
            val usable = group.models.filter { it.canSelect }.map { opt ->
                UnifiedModelPickerItem(
                    id = opt.id, providerId = opt.providerId, providerName = providerName,
                    providerSourceType = opt.providerSourceType, modelId = opt.modelId,
                    displayName = opt.displayName, contextWindow = opt.contextWindow,
                    supportsTools = CatalogCapability.TOOLS in opt.capabilities,
                    supportsVision = CatalogCapability.VISION in opt.capabilities,
                    supportsReasoning = opt.supportsReasoning, health = opt.health,
                    upstreamProviderId = opt.upstreamProviderId,
                    upstreamProviderName = opt.upstreamProviderName,
                    upstreamAccountCount = opt.upstreamAccountCount,
                )
            }
            usable.takeIf(List<*>::isNotEmpty)?.let {
                UnifiedModelPickerGroup(
                    group.providerId, providerName, group.providerSourceType,
                    providerBrandLogoRes(group.providerSourceType), it,
                )
            }
        }

    fun fromMeetingOptions(
        options: List<MeetingModelOption>,
        health: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
    ): List<UnifiedModelPickerGroup> = options
        .filter { it.selectionIssue == null }
        .groupBy { it.providerId }
        .values
        .mapNotNull { items ->
            val first = items.firstOrNull() ?: return@mapNotNull null
            val providerName = normalizeGatewayDisplayName(first.providerId, first.providerSourceType, first.providerName)
            val isGateway = first.providerId == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
            UnifiedModelPickerGroup(
                providerId = first.providerId, providerName = providerName,
                providerSourceType = first.providerSourceType,
                providerLogoRes = providerBrandLogoRes(first.providerSourceType),
                models = items.map { opt ->
                    val rawPrefix = if (opt.modelName.contains('/')) {
                        opt.modelName.substringBefore('/').substringBefore('@').trim().lowercase().takeIf { it.isNotBlank() }
                    } else null
                    val formattedUpstream = Model.formatUpstreamProviderName(rawPrefix)
                    val upstreamLabel = when {
                        isGateway -> formattedUpstream
                        formattedUpstream != null &&
                            !formattedUpstream.equals(providerName, ignoreCase = true) &&
                            !providerName.contains(formattedUpstream, ignoreCase = true) -> formattedUpstream
                        else -> null
                    }
                    UnifiedModelPickerItem(
                        id = opt.modelId, providerId = opt.providerId, providerName = providerName,
                        providerSourceType = opt.providerSourceType, modelId = opt.modelName,
                        displayName = opt.displayName.ifBlank { opt.modelName },
                        contextWindow = opt.contextWindow, supportsTools = opt.supportsTools,
                        supportsVision = opt.supportsVision, supportsReasoning = opt.supportsReasoning,
                        health = health[ModelHealthKey(opt.providerId, opt.modelId)]?.takeIf { it.wireModelId == opt.modelName },
                        upstreamProviderId = if (upstreamLabel != null) rawPrefix else null,
                        upstreamProviderName = upstreamLabel,
                    )
                },
            )
        }
}

/**
 * Gorgeous ColorOS-style collapsed-provider model picker used across Chat, Meeting Rooms,
 * Subagent settings, and Role/Fallback pickers.
 */
@Composable
internal fun UnifiedCollapsedModelPickerContent(
    groups: List<UnifiedModelPickerGroup>,
    selectedProviderId: String?,
    selectedModelId: String?,
    onSelect: (UnifiedModelPickerItem) -> Unit,
    modifier: Modifier = Modifier,
    searchPlaceholder: String = "搜索模型或服务商",
    emptyMessage: String = "未找到匹配的可用模型",
    topNotice: String? = null,
    specialOption: UnifiedModelSpecialOption? = null,
    horizontalPadding: Dp = 16.dp,
) {
    var query by remember { mutableStateOf("") }
    val expandedByProvider = remember { mutableStateMapOf<String, Boolean>() }
    val selectedUpstreamByProvider = remember { mutableStateMapOf<String, String>() }
    val filteredGroups = remember(groups, query) { UnifiedModelPickerCatalog.filterByQuery(groups, query) }
    val containsSelectionByProvider = remember(filteredGroups, selectedProviderId, selectedModelId) {
        if (selectedModelId == null) {
            emptySet()
        } else {
            buildSet {
                filteredGroups.forEach { group ->
                    if (group.models.any { item ->
                            item.id == selectedModelId && (selectedProviderId == null || item.providerId == selectedProviderId)
                        }
                    ) {
                        add(group.providerId)
                    }
                }
            }
        }
    }
    val listState = rememberLazyListState()
    val hasSearch = query.isNotBlank()
    val singleProvider = filteredGroups.size == 1
    val cardCorner = LocalNexoThemeTokens.current.radius.card
    val cardFillColor = LocalNexoThemeTokens.current.surface.card
    val topCardShape = remember(cardCorner) { RoundedCornerShape(topStart = cardCorner, topEnd = cardCorner) }
    val bottomCardShape = remember(cardCorner) { RoundedCornerShape(bottomStart = cardCorner, bottomEnd = cardCorner) }

    LaunchedEffect(query) {
        if (listState.firstVisibleItemIndex > 0) listState.scrollToItem(0)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        UnifiedModelSearchBar(
            query = query,
            onQueryChange = { query = it },
            placeholder = searchPlaceholder,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding)
                .padding(top = 4.dp, bottom = 8.dp),
        )
        if (!topNotice.isNullOrBlank()) {
            Text(
                text = topNotice,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding + 4.dp)
                    .padding(bottom = 8.dp),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
            contentPadding = PaddingValues(start = horizontalPadding, end = horizontalPadding, top = 2.dp, bottom = 16.dp),
        ) {
            if (specialOption != null && !hasSearch) {
                item(key = "unified_picker_special", contentType = "special") {
                    UnifiedSpecialOptionCard(
                        option = specialOption,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
            if (filteredGroups.isEmpty()) {
                item(key = "unified_picker_empty", contentType = "empty") {
                    Text(
                        text = emptyMessage,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 40.dp),
                    )
                }
            } else {
                filteredGroups.forEach { group ->
                    val expanded = hasSearch || singleProvider || (expandedByProvider[group.providerId] == true)
                    val containsSelection = group.providerId in containsSelectionByProvider
                    val upstreamFilters = group.models.mapNotNull { it.upstreamProviderName?.takeIf(String::isNotBlank) }.distinct()
                    val activeUpstreamFilter = selectedUpstreamByProvider[group.providerId]?.takeIf { it in upstreamFilters }
                    val visibleModels = if (activeUpstreamFilter != null) {
                        group.models.filter { it.upstreamProviderName == activeUpstreamFilter }
                    } else {
                        group.models
                    }
                    val flattenModels = expanded && group.models.size > 12
                    if (flattenModels) {
                        item(key = "provider:${group.providerId}", contentType = "provider_header") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(topCardShape)
                                    .background(cardFillColor),
                            ) {
                                UnifiedModelProviderHeaderRow(
                                    group = group,
                                    expanded = true,
                                    containsSelection = containsSelection,
                                    onToggleExpand = {
                                        if (!hasSearch && !singleProvider) {
                                            expandedByProvider[group.providerId] = false
                                        }
                                    },
                                )
                                if (upstreamFilters.size >= 2) {
                                    UnifiedUpstreamFilterStrip(
                                        upstreams = upstreamFilters,
                                        selected = activeUpstreamFilter,
                                        onSelect = { chosen ->
                                            if (chosen == null) selectedUpstreamByProvider.remove(group.providerId)
                                            else selectedUpstreamByProvider[group.providerId] = chosen
                                        },
                                    )
                                }
                            }
                        }
                        itemsIndexed(
                            items = visibleModels,
                            key = { _, item -> "model:${item.providerId}:${item.id}" },
                            contentType = { _, _ -> "model_row" },
                        ) { index, item ->
                            val isLast = index == visibleModels.lastIndex
                            val isSelected = selectedModelId == item.id &&
                                (selectedProviderId == null || selectedProviderId == item.providerId)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (isLast) Modifier.padding(bottom = 8.dp) else Modifier)
                                    .then(if (isLast) Modifier.clip(bottomCardShape) else Modifier)
                                    .background(cardFillColor),
                            ) {
                                NexoHairlineDivider(startInset = if (index == 0) 14.dp else 20.dp, endInset = 14.dp)
                                UnifiedSlimModelRow(item = item, selected = isSelected, onClick = { onSelect(item) })
                            }
                        }
                    } else {
                        item(key = "provider:${group.providerId}", contentType = "provider_card") {
                            UnifiedModelProviderAccordionCard(
                                group = group,
                                expanded = expanded,
                                containsSelection = containsSelection,
                                selectedProviderId = selectedProviderId,
                                selectedModelId = selectedModelId,
                                selectedUpstreamFilter = activeUpstreamFilter,
                                onSelectUpstreamFilter = { chosen ->
                                    if (chosen == null) selectedUpstreamByProvider.remove(group.providerId)
                                    else selectedUpstreamByProvider[group.providerId] = chosen
                                },
                                onToggleExpand = {
                                    if (!hasSearch && !singleProvider) {
                                        expandedByProvider[group.providerId] = !(expandedByProvider[group.providerId] == true)
                                    }
                                },
                                onSelect = onSelect,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UnifiedModelSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    InputField(
        query = query, onQueryChange = onQueryChange, onSearch = {}, expanded = false, onExpandedChange = {},
        label = placeholder,
        leadingIcon = {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), MiuixTheme.colorScheme.onSurfaceVariantSummary)
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }, minWidth = 28.dp, minHeight = 28.dp) {
                    Icon(Icons.Rounded.Close, "清除搜索", Modifier.size(16.dp), MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        } else null,
        modifier = modifier,
    )
}

@Composable
internal fun UnifiedSpecialOptionCard(
    option: UnifiedModelSpecialOption,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val interactionSource = rememberNexoInteractionSource()
    SettingsCard(modifier = modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
        NexoInteractiveRow(
            interactionSource = interactionSource,
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable(interactionSource = interactionSource, indication = nexoRippleIndication(), onClick = option.onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = null,
                fallbackIcon = option.icon,
                tint = if (option.selected) scheme.primary else scheme.onSurfaceVariantSummary,
                size = 28.dp,
                cornerRadius = 8.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = option.title,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp, lineHeight = 19.sp),
                    fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (option.selected) scheme.primary else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!option.subtitle.isNullOrBlank()) {
                    Text(
                        text = option.subtitle,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (option.selected) UnifiedSelectedCheckBadge()
        }
    }
}

@Composable
private fun UnifiedModelProviderHeaderRow(
    group: UnifiedModelPickerGroup,
    expanded: Boolean,
    containsSelection: Boolean,
    onToggleExpand: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val chevronRotationState = animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "provider-chevron",
    )
    val headerInteraction = rememberNexoInteractionSource()
    val countChipShape = remember { smoothShape(10.dp) }
    val logoRes = remember(group.providerLogoRes, group.providerSourceType) {
        group.providerLogoRes ?: providerBrandLogoRes(group.providerSourceType)
    }
    NexoInteractiveRow(
        interactionSource = headerInteraction,
        enabled = true,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(interactionSource = headerInteraction, indication = nexoRippleIndication(), onClick = onToggleExpand)
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        UnifiedBrandAvatar(
            logoRes = logoRes,
            fallbackIcon = Icons.Rounded.Dns,
            tint = scheme.primary,
            size = 28.dp,
            cornerRadius = 8.dp,
        )
        Text(
            text = group.providerName,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
            fontWeight = FontWeight.SemiBold,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!group.balanceBadge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .clip(countChipShape)
                    .background(scheme.primary.copy(alpha = 0.10f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = group.balanceBadge,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                    fontWeight = FontWeight.Medium,
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (containsSelection) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(scheme.primary))
        }
        Box(
            modifier = Modifier
                .clip(countChipShape)
                .background(if (containsSelection) scheme.primary.copy(alpha = 0.12f) else scheme.surfaceContainerHigh)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = "${group.models.size} 个模型",
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                fontWeight = FontWeight.Medium,
                color = if (containsSelection) scheme.primary else scheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
        }
        Icon(
            imageVector = Icons.Rounded.KeyboardArrowDown,
            contentDescription = if (expanded) "收起" else "展开",
            tint = scheme.onSurfaceVariantSummary.copy(alpha = 0.78f),
            modifier = Modifier
                .size(19.dp)
                .graphicsLayer { rotationZ = chevronRotationState.value },
        )
    }
}

@Composable
internal fun UnifiedModelProviderAccordionCard(
    group: UnifiedModelPickerGroup,
    expanded: Boolean,
    containsSelection: Boolean,
    selectedProviderId: String?,
    selectedModelId: String?,
    onToggleExpand: () -> Unit,
    onSelect: (UnifiedModelPickerItem) -> Unit,
    modifier: Modifier = Modifier,
    selectedUpstreamFilter: String? = null,
    onSelectUpstreamFilter: ((String?) -> Unit)? = null,
) {
    val upstreamFilters = remember(group.models) {
        group.models.mapNotNull { it.upstreamProviderName?.takeIf(String::isNotBlank) }.distinct()
    }
    var localUpstreamFilter by remember(group.providerId) { mutableStateOf<String?>(null) }
    val activeFilter = (if (onSelectUpstreamFilter != null) selectedUpstreamFilter else localUpstreamFilter)
        ?.takeIf { it in upstreamFilters }
    val visibleModels = remember(group.models, activeFilter) {
        if (activeFilter != null) group.models.filter { it.upstreamProviderName == activeFilter } else group.models
    }
    SettingsCard(modifier = modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            UnifiedModelProviderHeaderRow(
                group = group,
                expanded = expanded,
                containsSelection = containsSelection,
                onToggleExpand = onToggleExpand,
            )
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(animationSpec = tween(180)) + fadeIn(animationSpec = tween(150)),
                exit = shrinkVertically(animationSpec = tween(160)) + fadeOut(animationSpec = tween(120)),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (upstreamFilters.size >= 2) {
                        UnifiedUpstreamFilterStrip(
                            upstreams = upstreamFilters,
                            selected = activeFilter,
                            onSelect = { chosen ->
                                if (onSelectUpstreamFilter != null) onSelectUpstreamFilter(chosen)
                                else localUpstreamFilter = chosen
                            },
                        )
                    }
                    visibleModels.forEachIndexed { index, item ->
                        NexoHairlineDivider(startInset = if (index == 0) 14.dp else 20.dp, endInset = 14.dp)
                        val isSelected = selectedModelId == item.id &&
                            (selectedProviderId == null || selectedProviderId == item.providerId)
                        UnifiedSlimModelRow(item = item, selected = isSelected, onClick = { onSelect(item) })
                    }
                }
            }
        }
    }
}

@Composable
private fun UnifiedUpstreamFilterStrip(
    upstreams: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val chipShape = remember { smoothShape(10.dp) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val options: List<Pair<String, String?>> = buildList {
            add("全部" to null)
            upstreams.forEach { add(it to it) }
        }
        options.forEach { (label, value) ->
            val active = selected == value
            Box(
                modifier = Modifier
                    .clip(chipShape)
                    .background(if (active) scheme.primary.copy(alpha = 0.14f) else scheme.surfaceContainerHigh)
                    .clickable { onSelect(value) }
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (active) scheme.primary else scheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun UnifiedSlimModelRow(
    item: UnifiedModelPickerItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val interactionSource = rememberNexoInteractionSource()
    val upstreamBadge = remember(item.upstreamProviderName, item.upstreamAccountCount) {
        val name = item.upstreamProviderName?.trim()?.takeIf { it.isNotBlank() } ?: return@remember null
        val count = item.upstreamAccountCount ?: 0
        if (count > 1 && !name.contains("并行")) "$name · ${count}号并行" else name
    }
    val hasMeta = upstreamBadge != null || item.contextWindow != null || item.supportsTools || item.supportsVision || item.supportsReasoning
    val routePillShape = remember { smoothShape(6.dp) }
    NexoInteractiveRow(
        interactionSource = interactionSource,
        enabled = true,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .background(if (selected) scheme.primary.copy(alpha = 0.07f) else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = nexoRippleIndication(), onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.displayName,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp, lineHeight = 19.sp),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) scheme.primary else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                ModelHealthIndicator(item.modelId, item.health)
            }
            if (hasMeta) {
                val contextWindowLabel = remember(item.contextWindow) {
                    item.contextWindow?.takeIf { it > 0 }?.let(::formatCompactTokenCount)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (upstreamBadge != null) {
                        Box(
                            modifier = Modifier
                                .clip(routePillShape)
                                .background(scheme.primary.copy(alpha = 0.11f))
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                        ) {
                            Text(
                                text = upstreamBadge,
                                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                                fontWeight = FontWeight.Medium,
                                color = scheme.primary,
                                maxLines = 1,
                            )
                        }
                    }
                    if (contextWindowLabel != null) {
                        Text(
                            text = contextWindowLabel,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                            color = scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }
                    if (item.supportsTools) UnifiedCapabilityMicroBadge(Icons.Rounded.Build, "工具")
                    if (item.supportsVision) UnifiedCapabilityMicroBadge(Icons.Rounded.Visibility, "视觉")
                    if (item.supportsReasoning) UnifiedCapabilityMicroBadge(Icons.Rounded.Psychology, "思考")
                }
            }
        }
        if (selected) UnifiedSelectedCheckBadge()
    }
}

@Composable
private fun UnifiedCapabilityMicroBadge(icon: ImageVector, label: String) {
    val tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.82f)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(12.dp))
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
            color = tint,
            maxLines = 1,
        )
    }
}

@Composable
private fun UnifiedSelectedCheckBadge() {
    Box(
        modifier = Modifier.size(20.dp).clip(CircleShape).background(MiuixTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.Check, "已选中", Modifier.size(13.dp), MiuixTheme.colorScheme.onPrimary)
    }
}
