package io.github.mangi.nexo.ui.screens.metrics

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.metrics.MetricTrace
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable fun AgentTraceRow(step: MetricTrace, title: String, onClick: () -> Unit) {
    val pageH = LocalNexoThemeTokens.current.spacing.pageHorizontal + 8.dp
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = title, role = Role.Button, onClick = onClick).padding(horizontal = pageH, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.width(58.dp), horizontalAlignment = Alignment.End) {
            NexoSingleLineText("%.2fs".format(step.elapsedMs / 1000.0), style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        Box(Modifier.padding(top = 5.dp).size(7.dp).background(if (step.success == false || step.kind == "failed") MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary.copy(alpha = .6f), CircleShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val summary = metricTraceSummary(step)
            if (summary.isNotBlank()) Text(summary, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}


internal fun metricTraceSummary(step: MetricTrace): String =
    listOfNotNull(
        step.round?.let { "第 $it 轮" },
        step.label.takeIf { it.isNotBlank() },
        step.success?.let { if (it) "成功" else "失败" },
    ).joinToString(" · ")
