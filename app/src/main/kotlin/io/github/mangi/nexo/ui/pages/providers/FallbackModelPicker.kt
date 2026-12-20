package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.FallbackProviderChoice
import io.github.mangi.nexo.application.model.FallbackModelSelection
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.annotation.DrawableRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelPickerGroup
import io.github.mangi.nexo.ui.components.UnifiedModelPickerItem
import io.github.mangi.nexo.ui.components.UnifiedModelProviderAccordionCard
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.components.UnifiedModelSpecialOption
import io.github.mangi.nexo.ui.components.UnifiedSpecialOptionCard
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun FallbackModelPickerPage(
    providers: List<FallbackProviderChoice>,
    selected: FallbackModelSelection?,
    clearTitle: String,
    onDismissRequest: () -> Unit,
    onSelect: (ProviderSetting, Model) -> Unit,
    onClear: () -> Unit,
) {
    EntryBackHandler(enabled = true, onBack = onDismissRequest)
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var searchQuery by remember { mutableStateOf("") }
    val expandedByProvider = remember { mutableStateMapOf<String, Boolean>() }
    val choiceByProvider = remember(providers) { providers.associateBy { it.provider.id } }
    val quotaSnapshots by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val allGroups = remember(providers, quotaSnapshots) {
        providers.map { choice ->
            val sourceType = io.github.mangi.nexo.data.provider.ProviderSourceRegistry.resolve(choice.provider)
            UnifiedModelPickerGroup(
                providerId = choice.provider.id,
                providerName = choice.provider.name,
                providerSourceType = sourceType,
                providerLogoRes = providerBrandLogoRes(choice.provider),
                balanceBadge = if (choice.provider.usesMagpieGateway || choice.provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID) {
                    null
                } else {
                    quotaSnapshots[choice.provider.id]?.primaryLabel
                },
                models = choice.models.map { model ->
                    val showUpstream = choice.provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
                        !model.upstreamProviderName.isNullOrBlank()
                    val resolvedUpstreamName = if (showUpstream) {
                        model.upstreamDisplayLabel()
                    } else {
                        model.externalRelayUpstreamLabel(choice.provider.name)
                    }
                    UnifiedModelPickerItem(
                        id = model.id,
                        providerId = choice.provider.id,
                        providerName = choice.provider.name,
                        providerSourceType = sourceType,
                        modelId = model.modelId,
                        displayName = model.displayName.ifBlank { model.modelId },
                        contextWindow = model.effectiveContextWindow ?: model.contextWindow,
                        supportsTools = model.supportsTools,
                        supportsVision = model.supportsVision,
                        supportsReasoning = model.supportsReasoning,
                        upstreamProviderId = if (resolvedUpstreamName != null) model.effectiveUpstreamProviderId else null,
                        upstreamProviderName = resolvedUpstreamName,
                        upstreamAccountCount = if (showUpstream) model.upstreamAccountCount else null,
                    )
                },
            )
        }
    }
    val filteredGroups = remember(allGroups, searchQuery) {
        UnifiedModelPickerCatalog.filterByQuery(allGroups, searchQuery)
    }
    val hasSearch = searchQuery.isNotBlank()
    val singleProvider = filteredGroups.size == 1

    MiuixScaffoldPage(
        title = "选择模型",
        onBack = onDismissRequest,
    ) {
        item(key = "picker_search") {
            UnifiedModelSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索供应商或模型",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(top = 8.dp, bottom = 6.dp),
            )
        }
        if (!hasSearch) {
            item(key = "clear") {
                UnifiedSpecialOptionCard(
                    option = UnifiedModelSpecialOption(
                        title = clearTitle,
                        selected = selected == null,
                        icon = Icons.Rounded.Block,
                        onClick = onClear,
                    ),
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }
        if (filteredGroups.isEmpty()) {
            item(key = "picker_empty") {
                Text(
                    text = "未找到匹配的可用模型",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                )
            }
        } else {
            filteredGroups.forEach { group ->
                item(key = "fallback_provider:${group.providerId}") {
                    val expanded = hasSearch || singleProvider || (expandedByProvider[group.providerId] == true)
                    val containsSelection = selected != null && selected.provider.id == group.providerId &&
                        group.models.any { it.id == selected.model.id }
                    UnifiedModelProviderAccordionCard(
                        group = group,
                        expanded = expanded,
                        containsSelection = containsSelection,
                        selectedProviderId = selected?.provider?.id,
                        selectedModelId = selected?.model?.id,
                        onToggleExpand = {
                            if (!hasSearch && !singleProvider) {
                                expandedByProvider[group.providerId] = !(expandedByProvider[group.providerId] == true)
                            }
                        },
                        onSelect = { item ->
                            val choice = choiceByProvider[item.providerId] ?: return@UnifiedModelProviderAccordionCard
                            val model = choice.models.firstOrNull { it.id == item.id } ?: return@UnifiedModelProviderAccordionCard
                            onSelect(choice.provider, model)
                        },
                        modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun FallbackPickerRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    @DrawableRes logoRes: Int?,
    fallbackIcon: ImageVector = Icons.Rounded.Dns,
    avatarSize: Dp = 30.dp,
    trailingCheck: Boolean = false,
    trailingChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnifiedBrandAvatar(
            logoRes = logoRes,
            fallbackIcon = fallbackIcon,
            tint = if (fallbackIcon == Icons.Rounded.Block) scheme.onSurfaceVariantSummary else scheme.primary,
            size = avatarSize,
            cornerRadius = if (avatarSize >= 34.dp) 10.dp else 9.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) scheme.primary else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = scheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected && trailingCheck) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(18.dp),
            )
        } else if (trailingChevron) {
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = scheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                modifier = Modifier.size(17.dp),
            )
        }
    }
}
