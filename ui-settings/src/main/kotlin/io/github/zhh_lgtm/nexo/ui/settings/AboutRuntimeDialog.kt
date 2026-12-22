package io.github.zhh_lgtm.nexo.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun runtimeDetails(version: String, androidVersion: String, device: String, mode: String, systemBuild: String) =
    listOf(version, androidVersion, device, mode, systemBuild).filter(String::isNotBlank)

@Composable
fun AboutRuntimeDialog(
    title: String, version: String, androidVersion: String, device: String,
    mode: String, systemBuild: String, onDismiss: () -> Unit,
) {
    NexoFloatingDialog(onDismissRequest = onDismiss, contentPadding = 20.dp) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MiuixTheme.textStyles.title3)
            runtimeDetails(version, androidVersion, device, mode, systemBuild).forEach { line ->
                Text(line, style = MiuixTheme.textStyles.body2)
            }
        }
    }
}
