package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsCard

internal object NexoMetricCharts : MetricChartComponents {
    @Composable
    override fun Card(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
        NexoSettingsCard(modifier, content = content)
    }

    @Composable
    override fun Action(text: String, onClick: () -> Unit) {
        NexoCompactAction(text, onClick = onClick)
    }
}
