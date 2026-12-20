package io.github.mangi.nexo.ui.screens.terminal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LinuxEnvironmentStatusCard(
    title: String,
    mode: String,
    summary: String,
    busy: Boolean,
    message: String?,
    actionText: String?,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        modifier = Modifier
            .padding(horizontal = pageHorizontal)
            .padding(top = 8.dp, bottom = 12.dp),
        insideMargin = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = title, style = MiuixTheme.textStyles.headline1)
                Text(
                    text = mode,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (busy) InfiniteProgressIndicator(size = 20.dp)
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
            }
            message?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            actionText?.let {
                TextButton(
                    text = it,
                    enabled = actionEnabled,
                    onClick = onAction,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

/**
 * Single shared Ubuntu 24.04 LTS base status card:
 * displays shared rootfs & `/workspace`, instant Chroot <-> PRoot backend switch,
 * and manual Root ownership / SELinux MCS context verification & repair.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UbuntuSharedBaseCard(
    backend: LinuxExecutionBackend,
    rootfsPath: String,
    workspacePath: String,
    baseReady: Boolean,
    rootGranted: Boolean,
    selinuxRepairRecommended: Boolean,
    busy: Boolean,
    repairing: Boolean,
    onSwitchBackend: (LinuxExecutionBackend) -> Unit,
    onRepairOwnership: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal, vertical = 6.dp),
        insideMargin = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(
                    icon = NexoIcons.Layers,
                    tone = NexoIconTone.SYSTEM,
                    size = 34.dp,
                    glyphSize = 18.dp,
                )
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Ubuntu 24.04 共享底座",
                        style = MiuixTheme.textStyles.headline2,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    NexoStatusPill(
                        text = if (backend == LinuxExecutionBackend.CHROOT) "Chroot" else "PRoot",
                        tone = if (baseReady) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                    )
                }
            }

            if (selinuxRepairRecommended && baseReady) {
                Text(
                    text = "权限或 SELinux 标签异常，建议修复",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.error,
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    text = stringResource(R.string.linux_toolbox_normal),
                    selected = backend == LinuxExecutionBackend.PROOT,
                    enabled = !busy,
                    onClick = { onSwitchBackend(LinuxExecutionBackend.PROOT) },
                )
                NexoCompactAction(
                    text = stringResource(R.string.linux_toolbox_root),
                    selected = backend == LinuxExecutionBackend.CHROOT,
                    enabled = !busy && rootGranted,
                    onClick = { onSwitchBackend(LinuxExecutionBackend.CHROOT) },
                )
                NexoCompactAction(
                    text = if (repairing) "修复中…" else "修复权限 / SELinux",
                    icon = NexoIcons.BuildCircle,
                    selected = selinuxRepairRecommended,
                    enabled = !busy && baseReady,
                    onClick = onRepairOwnership,
                )
            }
        }
    }
}

@Composable
internal fun LinuxDistribution.displayName(): String = stringResource(R.string.linux_distribution_ubuntu)

@Composable
internal fun LinuxExecutionBackend.displayName(): String = stringResource(
    when (this) {
        LinuxExecutionBackend.PROOT -> R.string.capability_linux_proot
        LinuxExecutionBackend.CHROOT -> R.string.capability_linux_chroot
    },
)
