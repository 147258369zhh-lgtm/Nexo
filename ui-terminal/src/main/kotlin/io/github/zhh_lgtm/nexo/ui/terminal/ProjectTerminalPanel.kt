package io.github.zhh_lgtm.nexo.ui.terminal

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ProjectTerminalPanel(output: String, cwd: String, busy: Boolean, error: String?, detectedPort: Int?, connected: Boolean, onCommand: (String) -> Unit, onInput: (String) -> Unit, onStop: () -> Unit, onOpen: (Int) -> Unit) {
    var command by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        NexoSingleLineText(if (connected) cwd else if (error == null) "正在启动 Ubuntu…" else "Ubuntu 未连接", style = MiuixTheme.textStyles.footnote2)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("git status", "ls -la").forEach { quick ->
                Text(quick, Modifier.clickable(enabled = connected && !busy) { onCommand(quick) }
                    .heightIn(min = 44.dp).padding(10.dp),
                    style = MiuixTheme.textStyles.footnote1, color = if (connected && !busy) colors.primary else colors.onSurfaceVariantSummary)
            }
            detectedPort?.let { found ->
                Text("预览 $found", Modifier.clickable { onOpen(found) }.heightIn(min = 44.dp).padding(10.dp),
                    style = MiuixTheme.textStyles.footnote1, color = colors.primary)
            }
        }
        error?.let { Text(it, color = colors.error) }
        Text(output, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp).verticalScroll(rememberScrollState()), style = MiuixTheme.textStyles.footnote2)
        BasicTextField(command, { command = it }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
            textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface), singleLine = true,
            decorationBox = { inner -> if (command.isEmpty()) Text(if (busy) "输入运行中的程序内容" else "输入命令", color = colors.onSurfaceVariantSummary); inner() })
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Text("发送", Modifier.clickable(enabled = connected) { val value = command; if (value.isNotBlank()) { command = ""; if (busy) onInput(value) else onCommand(value) } }.padding(8.dp), color = colors.primary)
            if (busy) Text("停止", Modifier.clickable(onClick = onStop).padding(8.dp), color = colors.primary)
        }
        BasicTextField(port, { port = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
            textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface), singleLine = true,
            decorationBox = { inner -> if (port.isEmpty()) Text(detectedPort?.toString() ?: "输入 18000–18999 端口", color = colors.onSurfaceVariantSummary); inner() })
        val selectedPort = if (port.isBlank()) detectedPort else port.toIntOrNull()
        Text("打开本地预览", Modifier.clickable(enabled = selectedPort != null && selectedPort in 18000..18999) { onOpen(selectedPort!!) }.padding(8.dp),
            color = if (selectedPort != null && selectedPort in 18000..18999) colors.primary else colors.onSurfaceVariantSummary)
    }
}

fun projectPreviewPort(output: String): Int? = Regex("(?:https?://(?:127\\.0\\.0\\.1|localhost|0\\.0\\.0\\.0):)(18[0-9]{3})(?![0-9])", RegexOption.IGNORE_CASE)
    .findAll(output).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
