package io.github.mangi.nexo.ui.screens.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.app.displayName
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 终端两种视图互相切换的目标；工具栏只显示目标模式的图标，避免文字按钮挤占空间。 */
internal enum class TerminalModeTarget { CONSOLE, BLOCKS }

/**
 * 块式终端与控制台共用的工具栏：左侧环境分段切换，右侧会话、守护任务与视图切换图标。
 * 页面标题与返回由应用壳层持有，这里不重复标题。
 */
@Composable
internal fun TerminalToolbar(
    environment: TerminalEnvironment,
    linuxEnvironment: TerminalEnvironment,
    onSwitchEnvironment: (TerminalEnvironment) -> Unit,
    sessionCount: Int,
    daemonRunning: Boolean,
    onOpenSessions: () -> Unit,
    onOpenTasks: () -> Unit,
    modeTarget: TerminalModeTarget?,
    onSwitchMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = pageHorizontal),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EnvironmentSegments(
            options = listOf(TerminalEnvironment.ANDROID, linuxEnvironment),
            selected = environment,
            onSelect = onSwitchEnvironment,
        )
        Spacer(modifier = Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolbarIcon(
                icon = NexoIcons.Layers,
                contentDescription = stringResource(R.string.terminal_sessions),
                badge = sessionCount.takeIf { it > 1 }?.toString(),
                onClick = onOpenSessions,
            )
            ToolbarIcon(
                icon = NexoIcons.Insights,
                contentDescription = stringResource(R.string.terminal_daemon_tasks),
                dot = daemonRunning,
                onClick = onOpenTasks,
            )
            if (modeTarget != null) {
                ToolbarIcon(
                    icon = if (modeTarget == TerminalModeTarget.CONSOLE) NexoIcons.Terminal else NexoIcons.ViewAgenda,
                    contentDescription = stringResource(
                        if (modeTarget == TerminalModeTarget.CONSOLE) R.string.terminal_console_mode else R.string.terminal_block_mode,
                    ),
                    onClick = onSwitchMode,
                )
            }
        }
    }
}

@Composable
private fun EnvironmentSegments(
    options: List<TerminalEnvironment>,
    selected: TerminalEnvironment,
    onSelect: (TerminalEnvironment) -> Unit,
) {
    val tokens = LocalNexoThemeTokens.current
    val outerRadius = tokens.radius.sm
    val innerRadius = tokens.radius.innerFor(outerRadius, 3.dp)
    Row(
        modifier = Modifier
            .nexoGlassSurface(
                cornerRadius = outerRadius,
                elevated = false,
                shadowElevation = tokens.elevation.cardShadow,
                scaleCorner = false,
            )
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .then(
                        if (isSelected) {
                            Modifier.nexoControlSurface(
                                cornerRadius = innerRadius,
                                accent = tokens.accent,
                                elevated = true,
                                selected = true,
                                shadowElevation = tokens.elevation.cardShadow,
                                scaleCorner = false,
                            )
                        } else {
                            Modifier
                        },
                    )
                    .semantics {
                        role = Role.Tab
                        this.selected = isSelected
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelect(option) },
                    )
                    .padding(horizontal = tokens.spacing.chipHorizontal, vertical = tokens.spacing.chipVertical),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.displayName,
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) tokens.onSurface else tokens.onSurfaceMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ToolbarIcon(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    badge: String? = null,
    dot: Boolean = false,
) {
    val tokens = LocalNexoThemeTokens.current
    IconButton(onClick = onClick, minWidth = 40.dp, minHeight = 40.dp) {
        Box {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(20.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
            when {
                badge != null -> Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 6.dp, y = (-4).dp)
                        .clip(smoothShape(tokens.radius.xs))
                        .background(tokens.accent)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badge,
                        style = MiuixTheme.textStyles.footnote2,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.onAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                }
                dot -> Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-1).dp)
                        .size(6.dp)
                        .background(StatusSuccess, CircleShape),
                )
            }
        }
    }
}

/** 行内状态圆点：运行中为成功色，空闲为次要色，已退出为错误色。 */
@Composable
internal fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(7.dp)
            .background(color, CircleShape),
    )
}

/** 列表行尾的紧凑图标操作。 */
@Composable
internal fun RowIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = MiuixTheme.colorScheme.onSurfaceVariantActions,
) {
    IconButton(onClick = onClick, minWidth = 36.dp, minHeight = 36.dp) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(19.dp),
            tint = tint,
        )
    }
}
