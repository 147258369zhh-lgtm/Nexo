package io.github.mangi.nexo.ui.model

import io.github.mangi.nexo.application.model.modelHealthLabel
import io.github.mangi.nexo.application.model.modelCatalogDetails
import io.github.zhh_lgtm.nexo.ui.foundation.ModelSearchQuery
import androidx.compose.runtime.Immutable
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.CatalogCapability
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.catalogAcceptsChat
import io.github.mangi.nexo.data.model.catalogCapabilities
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isMagpieModelCompatible
import io.github.mangi.nexo.data.model.modelCatalogSource
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import java.text.NumberFormat
import java.util.Locale

@Immutable
internal data class AgentModelPickerUiState(
    val providerGroups: List<AgentModelProviderGroupUi> = emptyList(),
    val selectedModel: AgentModelOptionUi? = null,
    val isChanging: Boolean = false,
)

@Immutable
internal data class AgentModelProviderGroupUi(
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val models: List<AgentModelOptionUi>,
)

@Immutable
internal data class AgentModelOptionUi(
    val id: String,
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int?,
    val capabilities: List<CatalogCapability> = emptyList(),
    val supportsReasoning: Boolean = false,
    val source: String = "在线",
    val selectionIssue: String? = null,
    val health: ModelHealthRecord? = null,
    val upstreamProviderId: String? = null,
    val upstreamProviderName: String? = null,
    val upstreamAccountCount: Int? = null,
) {
    val canSelect: Boolean get() = selectionIssue == null
    val catalogDetails: String get() = modelCatalogDetails(source, capabilities, modelHealthLabel(health), selectionIssue)
}

@Immutable
internal data class AgentContextUsageUi(
    val contextTokens: Int?,
    val contextWindow: Int?,
) {
    val progress: Float?
        get() = contextUsageProgress(contextTokens, contextWindow)
}

internal object AgentModelPickerProjector {
    fun project(
        providers: List<ProviderSetting>,
        selectedProviderId: String?,
        selectedModelId: String?,
        health: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
    ): AgentModelPickerUiState = select(projectGroups(providers, health), selectedProviderId, selectedModelId)

    fun projectGroups(
        providers: List<ProviderSetting>,
        health: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
    ): List<AgentModelProviderGroupUi> = providers
        .asSequence()
        .filter { provider ->
            provider.isEnabled &&
                (provider.authMode == ProviderAuthModes.API_KEY || ProviderAuthModes.isOAuth(provider.authMode)) &&
                provider.hasUsableConnection()
        }
        .sortedBy(ProviderSetting::sortOrder)
        .mapNotNull { provider ->
            val sourceType = ProviderSourceRegistry.resolve(provider)
            val models = provider.models
                .asSequence()
                .filter { model ->
                    model.isEnabled &&
                        provider.isMagpieModelCompatible(model) &&
                        model.catalogAcceptsChat()
                }
                .sortedBy { it.sortOrder }
                .distinctBy(Model::id)
                .map { model -> provider.toOption(model, sourceType, health[ModelHealthKey(provider.id, model.id)]) }
                .toList()
            models.takeIf(List<*>::isNotEmpty)?.let {
                AgentModelProviderGroupUi(
                    providerId = provider.id,
                    providerName = provider.name,
                    providerSourceType = sourceType,
                    models = models,
                )
            }
        }
        .toList()

    fun select(
        groups: List<AgentModelProviderGroupUi>,
        selectedProviderId: String?,
        selectedModelId: String?,
    ): AgentModelPickerUiState {
        val available = groups.asSequence().flatMap { it.models.asSequence() }.filter { it.canSelect }
        val selectedModel = available.firstOrNull {
            it.id == selectedModelId && (selectedProviderId == null || it.providerId == selectedProviderId)
        } ?: available.firstOrNull()
        return AgentModelPickerUiState(
            providerGroups = groups,
            selectedModel = selectedModel,
        )
    }

    private fun ProviderSetting.toOption(model: Model, sourceType: String, health: ModelHealthRecord?): AgentModelOptionUi {
        val showUpstream = usesMagpieGateway || usesEmbeddedMagpie || !model.upstreamProviderName.isNullOrBlank()
        val resolvedUpstreamName = if (showUpstream) {
            model.upstreamDisplayLabel()
        } else {
            model.externalRelayUpstreamLabel(name)
        }
        val resolvedUpstreamId = if (resolvedUpstreamName != null) model.effectiveUpstreamProviderId else null
        return AgentModelOptionUi(
            id = model.id,
            providerId = id,
            providerName = name,
            providerSourceType = sourceType,
            modelId = model.modelId,
            displayName = model.displayName.ifBlank { model.modelId },
            contextWindow = model.effectiveContextWindow ?: model.contextWindow,
            capabilities = model.catalogCapabilities(),
            supportsReasoning = model.supportsReasoning,
            source = modelCatalogSource(model),
            selectionIssue = chatSelectionIssue(model),
            health = health?.takeIf { it.wireModelId == model.modelId },
            upstreamProviderId = resolvedUpstreamId,
            upstreamProviderName = resolvedUpstreamName,
            upstreamAccountCount = if (showUpstream) model.upstreamAccountCount else null,
        )
    }
}

internal val AgentModelPickerUiState.modelCount: Int
    get() = providerGroups.sumOf { it.models.size }

/** 服务商名称也参与匹配：搜索服务商时列出它的全部模型。 */
internal fun AgentModelPickerUiState.filterGroups(query: String): List<AgentModelProviderGroupUi> {
    val search = ModelSearchQuery(query)
    if (search.isEmpty) return providerGroups
    return providerGroups.mapNotNull { group ->
        val models = group.models.filter { model ->
            search.matches(
                model.displayName,
                model.modelId,
                group.providerName,
                model.upstreamProviderName.orEmpty(),
                model.upstreamProviderId.orEmpty(),
            )
        }
        models.takeIf(List<*>::isNotEmpty)?.let { group.copy(models = it) }
    }
}

internal fun latestContextUsage(
    messages: List<AgentChatMessageUi>,
    selectedModel: AgentModelOptionUi?,
): AgentContextUsageUi = latestContextUsageForWindow(messages, selectedModel?.contextWindow)

internal fun latestContextUsageForWindow(
    messages: List<AgentChatMessageUi>,
    contextWindow: Int?,
): AgentContextUsageUi {
    for (message in messages.asReversed()) {
        when (message) {
            is AgentMessageUi -> message.usage?.contextTokens?.let {
                return AgentContextUsageUi(it, contextWindow)
            }
            is SystemNoticeMessageUi -> if (message.code == SystemNoticeCode.ContextCompaction) {
                return AgentContextUsageUi(null, contextWindow)
            }
            else -> Unit
        }
    }
    return AgentContextUsageUi(null, contextWindow)
}

internal fun contextUsageProgress(contextTokens: Int?, contextWindow: Int?): Float? {
    if (contextTokens == null || contextTokens < 0 || contextWindow == null || contextWindow <= 0) {
        return null
    }
    return (contextTokens.toFloat() / contextWindow.toFloat()).coerceIn(0f, 1f)
}

internal fun formatContextUsage(
    usage: AgentContextUsageUi,
    noUsageText: String = "No usage data yet",
    noLimitText: String = "Context window unknown, so automatic compaction is off",
    locale: Locale = Locale.getDefault(),
): String = when {
    usage.contextWindow == null || usage.contextWindow <= 0 -> noLimitText
    usage.contextTokens == null -> noUsageText
    else -> {
        val percent = usage.contextTokens.toDouble() / usage.contextWindow.toDouble() * 100.0
        val percentFormat = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }
        "${formatCompactTokenCount(usage.contextTokens, locale)} / " +
            "${formatCompactTokenCount(usage.contextWindow, locale)} tokens · " +
            "${percentFormat.format(percent)}%"
    }
}

internal fun formatCompactTokenCount(value: Int, locale: Locale = Locale.getDefault()): String {
    val absolute = kotlin.math.abs(value.toLong())
    val divisor = when {
        absolute >= 1_000_000 -> 1_000_000.0
        absolute >= 1_000 -> 1_000.0
        else -> return NumberFormat.getIntegerInstance(locale).format(value)
    }
    val suffix = if (divisor == 1_000_000.0) "M" else "K"
    val formatted = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 2
        isGroupingUsed = false
    }.format(value / divisor)
    return "$formatted$suffix"
}
