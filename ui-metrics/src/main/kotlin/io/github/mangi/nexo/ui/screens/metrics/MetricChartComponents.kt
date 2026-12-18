package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Charts use the host's themed card and button, including their current appearance settings. */
interface MetricChartComponents {
    @Composable
    fun Card(modifier: Modifier, content: @Composable ColumnScope.() -> Unit)

    @Composable
    fun Action(text: String, onClick: () -> Unit)
}
