package io.github.mangi.nexo.ui.plugins

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenCardSurface
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class MiniAppLauncherTile(
    val id: String,
    val name: String,
    val subtitle: String = "",
    val badge: String = name.take(1).ifBlank { "N" },
    val pinned: Boolean = false,
    val operational: Boolean = true,
    val accentKey: String = id,
)

/** Sorts launcher tiles so pinned apps lead, followed by operational status and display name. */
fun orderMiniAppTiles(
    tiles: List<MiniAppLauncherTile>,
    pinnedIds: Set<String> = emptySet(),
): List<MiniAppLauncherTile> = tiles
    .map { tile -> if (tile.id in pinnedIds) tile.copy(pinned = true) else tile }
    .sortedWith(
        compareByDescending<MiniAppLauncherTile> { it.pinned }
            .thenByDescending { it.operational }
            .thenBy { it.name.lowercase() },
    )

private val quickLaunchAccents = listOf(
    Color(0xFF2D7FF9),
    Color(0xFF18B57E),
    Color(0xFF7B61FF),
    Color(0xFFF58A1F),
    Color(0xFFE0527B),
    Color(0xFF00A3BF),
)

private fun accentColorFor(key: String): Color {
    val index = abs(key.hashCode()) % quickLaunchAccents.size
    return quickLaunchAccents[index]
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MiniAppQuickLaunchGrid(
    tiles: List<MiniAppLauncherTile>,
    onLaunch: (MiniAppLauncherTile) -> Unit,
    onTogglePin: (MiniAppLauncherTile) -> Unit,
    onOpenPluginCenter: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "Mini App 快捷启动",
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    Card(
        modifier = modifier
            .fillMaxWidth()
            .nexoTokenCardSurface(cornerRadius = themeTokens.radius.card),
        cornerRadius = themeTokens.radius.card,
        colors = CardDefaults.defaultColors(Color.Transparent, colors.onSurface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
                Text(
                    "长按可置顶",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
            }

            // Append a trailing "应用工坊" tile so every user can open/create new Mini Apps in 1 tap.
            val rows: List<List<MiniAppLauncherTile?>> = buildList {
                val items: List<MiniAppLauncherTile?> = tiles.take(11) + listOf(null)
                var index = 0
                while (index < items.size) {
                    val slice = items.subList(index, minOf(index + 4, items.size))
                    add(slice)
                    index += 4
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (col in 0 until 4) {
                            val item = rowItems.getOrNull(col)
                            if (col >= rowItems.size) {
                                Spacer(Modifier.weight(1f))
                            } else if (item == null) {
                                CenterActionTile(
                                    modifier = Modifier.weight(1f),
                                    onClick = onOpenPluginCenter,
                                )
                            } else {
                                LauncherTileCell(
                                    tile = item,
                                    onClick = { onLaunch(item) },
                                    onLongClick = { onTogglePin(item) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LauncherTileCell(
    tile: MiniAppLauncherTile,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val tileShape = RoundedCornerShape(themeTokens.radius.sm)
    val accent = accentColorFor(tile.accentKey)
    val badgeBg = if (tile.operational) accent.copy(alpha = if (themeTokens.isDark) 0.20f else 0.14f) else themeTokens.surface.nestedWell
    val badgeFg = if (tile.operational) accent else colors.onSurfaceVariantSummary
    Column(
        modifier = modifier
            .clip(tileShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(tileShape)
                    .background(badgeBg)
                    .border(
                        width = if (tile.pinned) 1.2.dp else themeTokens.border.hairlineWidth,
                        color = if (tile.pinned) accent.copy(alpha = 0.55f) else themeTokens.border.hairlineColor,
                        shape = tileShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                NexoSingleLineText(
                    text = tile.badge.take(2),
                    color = badgeFg,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (tile.pinned) {
                Box(
                    modifier = Modifier
                        .padding(2.dp)
                        .size(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(accent),
                )
            }
        }
        NexoSingleLineText(
            text = tile.name,
            style = MiuixTheme.textStyles.footnote2,
            color = if (tile.operational) colors.onSurface else colors.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CenterActionTile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val tileShape = RoundedCornerShape(themeTokens.radius.sm)
    Column(
        modifier = modifier
            .clip(tileShape)
            .combinedClickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(tileShape)
                .background(colors.primary.copy(alpha = if (themeTokens.isDark) 0.16f else 0.10f))
                .border(themeTokens.border.hairlineWidth, colors.primary.copy(alpha = 0.30f), tileShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "+",
                color = colors.primary,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        NexoSingleLineText(
            text = "插件中心",
            style = MiuixTheme.textStyles.footnote2,
            color = colors.primary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
