package io.github.mangi.nexo.ui.screens.localmodel

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.LocalDevicePerformanceSnapshot
import io.github.mangi.nexo.application.localmodel.isPresetRecommendedForDevice
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelPreset
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.localModelBrandLogoRes
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogCandidate
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogChrome
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogKind as LocalModelTypeFilter
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogLabels
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogTier
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelCatalogContent
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CatalogFilterOrder = listOf(
    LocalModelTypeFilter.TEXT,
    LocalModelTypeFilter.VISION,
    LocalModelTypeFilter.ASR,
    LocalModelTypeFilter.TTS,
    LocalModelTypeFilter.EMBEDDING,
)

internal fun localModelTypeFallbackIcon(type: LocalModelTypeFilter): ImageVector = when (type) {
    LocalModelTypeFilter.TEXT -> Icons.Rounded.ChatBubbleOutline
    LocalModelTypeFilter.VISION -> Icons.Rounded.Image
    LocalModelTypeFilter.ASR -> Icons.Rounded.Mic
    LocalModelTypeFilter.TTS -> Icons.Rounded.GraphicEq
    LocalModelTypeFilter.EMBEDDING -> Icons.Rounded.Hub
}

internal fun localModelTypeTint(type: LocalModelTypeFilter): Color = when (type) {
    LocalModelTypeFilter.TEXT -> Color(0xFF2E6BFF)
    LocalModelTypeFilter.VISION -> Color(0xFF8B5CF6)
    LocalModelTypeFilter.ASR -> Color(0xFF10B981)
    LocalModelTypeFilter.TTS -> Color(0xFFF59E0B)
    LocalModelTypeFilter.EMBEDDING -> Color(0xFF06B6D4)
}

@Composable
internal fun localModelTypeLabel(type: LocalModelTypeFilter): String = when (type) {
    LocalModelTypeFilter.TEXT -> "文本对话"
    LocalModelTypeFilter.VISION -> "视觉理解"
    LocalModelTypeFilter.ASR -> "语音识别"
    LocalModelTypeFilter.TTS -> "语音合成"
    LocalModelTypeFilter.EMBEDDING -> "向量"
}

@Composable
internal fun localCatalogTierLabel(tier: LocalCatalogTier): String = stringResource(
    when (tier) {
        LocalCatalogTier.LIGHT -> R.string.local_models_catalog_tier_light
        LocalCatalogTier.BALANCED -> R.string.local_models_catalog_tier_balanced
        LocalCatalogTier.HIGH -> R.string.local_models_catalog_tier_high
        LocalCatalogTier.LARGE -> R.string.local_models_catalog_tier_large
    },
)

@Composable
internal fun localCatalogTitle(preset: LocalModelPreset): String =
    preset.displayName.takeIf(String::isNotBlank) ?: when (preset.id) {
        LocalModelPreset.Qwen3DynamicInt4.id -> stringResource(R.string.local_models_qwen3_title)
        LocalModelPreset.Qwen3OnePointSevenB.id -> stringResource(R.string.local_models_qwen17_title)
        LocalModelPreset.Qwen3FourB.id -> stringResource(R.string.local_models_qwen4_title)
        LocalModelPreset.Gemma3OneBInt4.id -> stringResource(R.string.local_models_gemma3_title)
        LocalModelPreset.Gemma4E2B.id -> stringResource(R.string.local_models_gemma4_title)
        LocalModelPreset.Qwen25Small.id -> stringResource(R.string.local_models_qwen_title)
        LocalModelPreset.Qwen25OnePointFiveB.id -> stringResource(R.string.local_models_qwen15_title)
        LocalModelPreset.Qwen25ThreeB.id -> stringResource(R.string.local_models_qwen25_3b_title)
        else -> preset.id
    }

@Composable
internal fun LocalModelTypeFilterBar(
    selectedType: LocalModelTypeFilter,
    onSelectType: (LocalModelTypeFilter) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val isDark = LocalNexoThemeTokens.current.isDark
    val containerShape = smoothShape(14.dp)
    val pillShape = smoothShape(11.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(containerShape)
            .background(colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.045f), containerShape)
            .border(0.5.dp, colors.outline.copy(alpha = if (isDark) 0.16f else 0.12f), containerShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CatalogFilterOrder.forEach { filter ->
            val selected = filter == selectedType
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val pillBg = when {
                selected -> colors.surface
                pressed -> colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.05f)
                else -> Color.Transparent
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(32.dp)
                    .nexoPressScale(interaction, enabled = true, pressedScale = 0.96f, label = "filter-${filter.name}")
                    .clip(pillShape)
                    .background(pillBg, pillShape)
                    .then(
                        if (selected) {
                            Modifier.border(0.5.dp, colors.outline.copy(alpha = if (isDark) 0.22f else 0.14f), pillShape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = { onSelectType(filter) },
                    )
                    .padding(horizontal = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = localModelTypeLabel(filter),
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) colors.primary else colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun LocalPremiumModelsCard(
    downloadInProgress: Boolean,
    activeDownloadPresetId: String?,
    installedRecords: Map<String, LocalModelRecord>,
    busy: Boolean,
    typeFilter: LocalModelTypeFilter,
    presets: List<LocalModelPreset>,
    snapshot: LocalDevicePerformanceSnapshot,
    onDownload: (LocalModelPreset) -> Unit,
    onStart: (LocalModelRecord) -> Unit,
) {
    val presetsById = remember(presets) { presets.associateBy { it.id } }
    val candidates = remember(presets, installedRecords, snapshot) {
        presets.map { preset ->
            LocalCatalogCandidate(
                id = preset.id,
                tier = localCatalogTier(preset),
                kind = localPresetType(preset),
                input = preset.inputModalities.map(String::lowercase).toSet(),
                output = preset.outputModalities.map(String::lowercase).toSet(),
                installed = installedRecords.containsKey(preset.id),
                recommendedForDevice = isPresetRecommendedForDevice(preset, snapshot.totalRamBytes, Build.SOC_MODEL),
                format = LocalModelFormat.fromFileName(preset.url)?.name?.replace('_', '-') ?: "MODEL",
                size = preset.expectedSizeBytes?.let(::formatLocalModelBytes) ?: "—",
            )
        }
    }
    LocalModelCatalogContent(
        candidates = candidates,
        filter = typeFilter,
        downloadInProgress = downloadInProgress,
        activeDownloadPresetId = activeDownloadPresetId,
        busy = busy,
        labels = LocalCatalogLabels(
            title = if (typeFilter == LocalModelTypeFilter.TEXT) {
                stringResource(R.string.local_models_catalog_recommended)
            } else {
                localModelTypeLabel(typeFilter)
            },
            empty = stringResource(R.string.local_models_empty),
            installed = stringResource(R.string.local_models_badge_installed),
            download = stringResource(R.string.local_models_download),
            start = "启动",
        ),
        titleFor = { id -> localCatalogTitle(presetsById.getValue(id)) },
        kindLabel = { localModelTypeLabel(it) },
        tierLabel = { localCatalogTierLabel(it) },
        kindIcon = ::localModelTypeFallbackIcon,
        startIcon = Icons.Rounded.PlayArrow,
        downloadIcon = Icons.Rounded.Download,
        onDownload = { id -> presetsById[id]?.let(onDownload) },
        onStart = { id -> installedRecords[id]?.let(onStart) },
        chrome = AppLocalCatalogChrome,
        leadingIcon = { candidate ->
            val preset = presetsById[candidate.id]
            val title = preset?.let { localCatalogTitle(it) } ?: candidate.id
            UnifiedBrandAvatar(
                logoRes = localModelBrandLogoRes(title) ?: localModelBrandLogoRes(candidate.id),
                fallbackIcon = localModelTypeFallbackIcon(candidate.kind),
                tint = localModelTypeTint(candidate.kind),
                size = 38.dp,
                cornerRadius = 10.dp,
            )
        },
    )
}

private object AppLocalCatalogChrome : LocalCatalogChrome {
    @Composable
    override fun Section(title: String, content: @Composable ColumnScope.() -> Unit) =
        ProviderSection(title = title, content = content)

    @Composable
    override fun Badge(text: String) = TagChip(text, TagChipTone.Emphasized)

    @Composable
    override fun Progress(modifier: Modifier) {
        val colors = MiuixTheme.colorScheme
        val isDark = LocalNexoThemeTokens.current.isDark
        val shape = RoundedCornerShape(16.dp)
        Box(
            modifier = modifier
                .clip(shape)
                .background(colors.primary.copy(alpha = if (isDark) 0.18f else 0.10f), shape)
                .border(0.75.dp, colors.primary.copy(alpha = 0.28f), shape),
            contentAlignment = Alignment.Center,
        ) {
            InfiniteProgressIndicator(size = 16.dp)
        }
    }

    @Composable
    override fun Action(
        icon: ImageVector,
        description: String,
        enabled: Boolean,
        iconOnly: Boolean,
        prominent: Boolean,
        onClick: () -> Unit,
    ) = LocalCompactAction(
        icon = icon,
        description = description,
        enabled = enabled,
        prominent = prominent,
        iconOnly = iconOnly,
        height = 32.dp,
        fixedWidth = if (iconOnly) 36.dp else 72.dp,
        iconSize = if (iconOnly) 17.dp else if (prominent) 16.dp else 15.dp,
        onClick = onClick,
    )
}
