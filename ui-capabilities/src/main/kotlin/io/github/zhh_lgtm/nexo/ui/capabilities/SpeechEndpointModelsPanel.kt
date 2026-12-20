package io.github.zhh_lgtm.nexo.ui.capabilities

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.basic.BasicComponent

data class SpeechEndpointModelRow(val name: String, val status: String, val download: (() -> Unit)?)

@Composable
fun SpeechEndpointModelsPanel(
    rows: List<SpeechEndpointModelRow>,
) {
    Column {
        rows.forEach { row ->
            BasicComponent(title = row.name, summary = row.status, onClick = row.download)
        }
    }
}
