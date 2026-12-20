package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.model.ActiveRunSummaryUi
import io.github.mangi.nexo.ui.model.RunStatusUi
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AgentStatusCard(
    activeRun: ActiveRunSummaryUi,
    onOpenRun: () -> Unit,
    onStopRun: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.settingsHorizontalInset, vertical = 6.dp)
            .nexoGlassSurface(cornerRadius = 18.dp, elevated = true, shadowElevation = 4.dp),
        cornerRadius = 18.dp,
        colors = if (glass) CardDefaults.defaultColors(color = androidx.compose.ui.graphics.Color.Transparent) else CardDefaults.defaultColors(),
        onClick = onOpenRun,
    ) {
        Column(modifier = Modifier.padding(tokens.cardContentPadding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusIndicator(status = activeRun.status)
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = activeRun.title,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurfaceContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = activeRun.currentStep,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = activeRun.elapsedLabel,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
                if (activeRun.status == RunStatusUi.Running) {
                    TextButton(
                        text = stringResource(R.string.ui_stop_a17f70),
                        onClick = onStopRun,
                        colors = ButtonDefaults.textButtonColors(),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusIndicator(status: RunStatusUi) {
    when (status) {
        RunStatusUi.Running -> InfiniteProgressIndicator(
            modifier = Modifier.size(18.dp),
            color = MiuixTheme.colorScheme.primary,
        )
        RunStatusUi.Success -> Icon(
            imageVector = NexoIcons.Check,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MiuixTheme.colorScheme.primary,
        )
        RunStatusUi.Failed -> Icon(
            imageVector = NexoIcons.Close,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MiuixTheme.colorScheme.primary,
        )
        RunStatusUi.Cancelled -> Icon(
            imageVector = NexoIcons.MoreHoriz,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
        )
    }
}
