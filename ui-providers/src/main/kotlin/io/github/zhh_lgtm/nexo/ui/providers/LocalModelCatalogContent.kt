package io.github.zhh_lgtm.nexo.ui.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenWellSurface
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Order matches the model library filter saved by the host. */
enum class LocalCatalogKind { TEXT, TTS, ASR, VISION, EMBEDDING }

enum class LocalCatalogTier { LIGHT, BALANCED, HIGH, LARGE }

data class LocalCatalogCandidate(
    val id: String,
    val tier: LocalCatalogTier,
    val kind: LocalCatalogKind,
    val input: Set<String>,
    val output: Set<String>,
    val installed: Boolean,
    val recommendedForDevice: Boolean,
    val format: String,
    val size: String,
) {
    internal fun matches(filter: LocalCatalogKind): Boolean = when (filter) {
        LocalCatalogKind.TEXT -> "text" in input && "text" in output
        LocalCatalogKind.TTS -> "text" in input && "audio" in output
        LocalCatalogKind.ASR -> "audio" in input && "text" in output
        LocalCatalogKind.VISION -> "image" in input
        LocalCatalogKind.EMBEDDING -> "embedding" in output
    }
}

@Immutable
data class LocalCatalogLabels(val title: String, val empty: String, val installed: String, val download: String, val start: String)

/** Retains the host theme and shared controls; the catalog decides what and when to render. */
interface LocalCatalogChrome {
    @Composable fun Section(title: String, content: @Composable ColumnScope.() -> Unit)
    @Composable fun Badge(text: String)
    @Composable fun Progress(modifier: Modifier)
    @Composable fun Action(
        icon: ImageVector,
        description: String,
        enabled: Boolean,
        iconOnly: Boolean,
        prominent: Boolean = false,
        onClick: () -> Unit,
    )
}

internal enum class LocalCatalogAction { Downloading, Start, Download }
internal data class LocalCatalogRowState(val action: LocalCatalogAction, val enabled: Boolean)
internal data class LocalCatalogGroup(val tier: LocalCatalogTier?, val rows: List<LocalCatalogCandidate>)

internal fun groupLocalCatalog(candidates: List<LocalCatalogCandidate>, filter: LocalCatalogKind): List<LocalCatalogGroup> {
    val rows = candidates.filter { it.matches(filter) }
    if (rows.isEmpty()) return emptyList()
    return if (filter == LocalCatalogKind.TEXT) {
        val tiers = rows.groupBy(LocalCatalogCandidate::tier)
        LocalCatalogTier.entries.mapNotNull { tier -> tiers[tier]?.let { LocalCatalogGroup(tier, it) } }
    } else listOf(LocalCatalogGroup(null, rows))
}

internal fun LocalCatalogCandidate.rowState(busy: Boolean, downloadInProgress: Boolean, activeDownloadId: String?): LocalCatalogRowState {
    val downloading = activeDownloadId == id
    val action = when {
        downloading -> LocalCatalogAction.Downloading
        installed -> LocalCatalogAction.Start
        else -> LocalCatalogAction.Download
    }
    return LocalCatalogRowState(action, !downloading && !busy && (installed || !downloadInProgress))
}

private val CatalogInstalledGreen = Color(0xFF22BE7A)

@Composable
fun LocalModelCatalogContent(
    candidates: List<LocalCatalogCandidate>,
    filter: LocalCatalogKind,
    downloadInProgress: Boolean,
    activeDownloadPresetId: String?,
    busy: Boolean,
    labels: LocalCatalogLabels,
    titleFor: @Composable (String) -> String,
    kindLabel: @Composable (LocalCatalogKind) -> String,
    tierLabel: @Composable (LocalCatalogTier) -> String,
    kindIcon: (LocalCatalogKind) -> ImageVector,
    startIcon: ImageVector,
    downloadIcon: ImageVector,
    onDownload: (String) -> Unit,
    onStart: (String) -> Unit,
    chrome: LocalCatalogChrome,
    leadingIcon: (@Composable (LocalCatalogCandidate) -> Unit)? = null,
) {
    val groups = remember(candidates, filter) { groupLocalCatalog(candidates, filter) }
    chrome.Section(labels.title) {
        groups.forEachIndexed { groupIndex, group ->
            if (groupIndex > 0) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            }
            group.tier?.let { tier ->
                Text(
                    text = tierLabel(tier),
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            group.rows.forEachIndexed { rowIndex, candidate ->
                if (rowIndex > 0) {
                    NexoHairlineDivider(startInset = 66.dp, endInset = 16.dp)
                }
                val row = candidate.rowState(busy, downloadInProgress, activeDownloadPresetId)
                LocalCatalogModelRow(
                    candidate = candidate,
                    row = row,
                    labels = labels,
                    title = { titleFor(candidate.id) },
                    icon = kindIcon(candidate.kind),
                    leadingIcon = leadingIcon,
                    startIcon = startIcon,
                    downloadIcon = downloadIcon,
                    chrome = chrome,
                    onClick = {
                        if (row.enabled) when (row.action) {
                            LocalCatalogAction.Start -> onStart(candidate.id)
                            LocalCatalogAction.Download -> onDownload(candidate.id)
                            LocalCatalogAction.Downloading -> Unit
                        }
                    },
                )
            }
        }
        if (groups.isEmpty()) BasicComponent(title = labels.empty)
    }
}

@Composable
private fun LocalCatalogModelRow(
    candidate: LocalCatalogCandidate,
    row: LocalCatalogRowState,
    labels: LocalCatalogLabels,
    title: @Composable () -> String,
    icon: ImageVector,
    leadingIcon: (@Composable (LocalCatalogCandidate) -> Unit)?,
    startIcon: ImageVector,
    downloadIcon: ImageVector,
    chrome: LocalCatalogChrome,
    onClick: () -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = row.enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leadingIcon != null) {
            leadingIcon(candidate)
        } else {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .nexoTokenWellSurface(cornerRadius = themeTokens.radius.sm),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            NexoSingleLineText(
                text = title(),
                style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp, lineHeight = 20.sp),
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                when {
                    candidate.installed -> {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(CatalogInstalledGreen, CircleShape),
                        )
                        NexoSingleLineText(
                            text = labels.installed,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = CatalogInstalledGreen,
                        )
                        NexoSingleLineText(
                            text = "· ${candidate.size} · ${candidate.format}",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    candidate.recommendedForDevice -> {
                        NexoSingleLineText(
                            text = "本机推荐",
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary,
                        )
                        NexoSingleLineText(
                            text = "· ${candidate.size} · ${candidate.format}",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    else -> {
                        NexoSingleLineText(
                            text = "${candidate.size} · ${candidate.format}",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        when (row.action) {
            LocalCatalogAction.Downloading -> chrome.Progress(Modifier.size(width = 72.dp, height = 32.dp))
            LocalCatalogAction.Start -> chrome.Action(
                icon = startIcon,
                description = labels.start,
                enabled = row.enabled,
                iconOnly = false,
                prominent = true,
                onClick = onClick,
            )
            LocalCatalogAction.Download -> chrome.Action(
                icon = downloadIcon,
                description = labels.download,
                enabled = row.enabled,
                iconOnly = true,
                prominent = false,
                onClick = onClick,
            )
        }
    }
}
