package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNumberColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class ProjectEditUi(val added: Int, val removed: Int, val patch: String, val undone: Boolean)

@Composable
private fun additionColor() = if (MiuixTheme.colorScheme.surface.luminance() < .4f) Color(0xFF58D99B) else Color(0xFF087744)

@Composable
fun ProjectEditCounts(edit: ProjectEditUi) {
    Row {
        NexoNumberColumn("+${edit.added}", width = 46.dp, style = MiuixTheme.textStyles.footnote2, color = additionColor())
        NexoNumberColumn("-${edit.removed}", width = 46.dp, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error)
    }
}

@Composable
fun ProjectPatch(patch: String) {
    val colors = MiuixTheme.colorScheme
    val plus = additionColor()
    val diff = remember(patch, plus, colors) {
        androidx.compose.ui.text.buildAnnotatedString {
            patch.lineSequence().forEach { line ->
                val color = when {
                    line.startsWith("+++") || line.startsWith("---") -> colors.onSurfaceVariantSummary
                    line.startsWith("+") -> plus
                    line.startsWith("-") -> colors.error
                    else -> colors.onSurface
                }
                pushStyle(androidx.compose.ui.text.SpanStyle(color = color))
                appendLine(line)
                pop()
            }
        }
    }
    SelectionContainer {
        Text(diff, Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())
            .horizontalScroll(rememberScrollState()), style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace))
    }
}

@Composable
fun ProjectEditPanel(edit: ProjectEditUi, onUndo: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(edit) { mutableStateOf(false) }
    var conflict by remember(edit) { mutableStateOf(false) }
    Column {
        ProjectPatch(edit.patch)
        if (conflict) Text("无法安全撤销，请检查项目权限和后续改动。", color = MiuixTheme.colorScheme.error)
        Text(
            when {
                edit.undone -> "已撤销"
                busy -> "正在撤销…"
                else -> "撤销本次改动"
            },
            Modifier.clickable(enabled = !busy && !edit.undone) {
                busy = true
                scope.launch {
                    try {
                        onUndo()
                        conflict = false
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        conflict = true
                    } finally {
                        busy = false
                    }
                }
            }.padding(vertical = 14.dp),
            color = MiuixTheme.colorScheme.primary,
        )
    }
}
