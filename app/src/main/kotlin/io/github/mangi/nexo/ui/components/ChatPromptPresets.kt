package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.application.prompt.promptPresetAccess
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.mangi.nexo.ui.screens.prompt.presetTitle
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SelectedPromptPreset(editor: ConversationEditorState) {
    val selected = editor.preset ?: return
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp)).background(colors.primary.copy(alpha = .08f)).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(selected.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = colors.primary, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium)
        NexoGlassIconButton(onClick = { editor.selectPreset(null) }, size = ComposerActionButtonSize, elevated = false) {
            NexoSculptedIcon(Icons.Rounded.Close, "移除模板", size = ComposerActionGlyphSize, tint = colors.primary)
        }
    }
}

@Composable
internal fun PromptPresetButton(
    enabled: Boolean,
    selected: DraftPreset?,
    onChoose: (PromptTemplate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    var open by remember { mutableStateOf(false) }
    NexoGlassIconButton(modifier = modifier, enabled = enabled, size = ComposerActionButtonSize,
        selected = selected != null, elevated = false, onClick = { keyboard?.hide(); open = true }) {
        NexoSculptedIcon(Icons.Rounded.Add, "添加会话模板", size = ComposerActionGlyphSize,
            tint = if (selected != null) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface)
    }
    if (!open) return
    var templates by remember { mutableStateOf<List<PromptTemplate>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            templates = promptPresetAccess.templates()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    NexoWindowBottomSheet(show = open, title = "会话模板", onDismissRequest = { open = false }) {
        val colors = MiuixTheme.colorScheme
        val available = templates.orEmpty()
        if (available.isEmpty()) {
            Text(when {
                failed -> "模板读取失败"
                templates == null -> "正在读取模板…"
                else -> "指令注入中暂无已启用的模板"
            }, modifier = Modifier.padding(16.dp), color = colors.onSurfaceVariantSummary)
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(available, key = { it.id }) { template ->
                    val preset = template.preset
                    val active = selected?.id == template.id
                    val missing = preset.references.count { it.missing }
                    val details = buildList {
                        preset.mode?.let { add(it.presetTitle()) }
                        if (preset.references.isNotEmpty()) add("${preset.references.size} 项资料")
                        if (preset.recommendedTools.isNotEmpty()) add("${preset.recommendedTools.size} 个工具")
                    }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(if (active) colors.primary.copy(alpha = .08f) else colors.onSurface.copy(alpha = .04f))
                        .clickable(enabled = enabled && missing == 0) { onChoose(template); open = false }
                        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(template.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val summary = preset.requirements.ifBlank { template.description }
                            if (summary.isNotBlank()) Text(summary, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
                            if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MiuixTheme.textStyles.footnote1,
                                color = colors.primary)
                            if (missing > 0) Text("请在指令注入中重新选择 $missing 项资料",
                                style = MiuixTheme.textStyles.footnote1, color = colors.error)
                        }
                        if (active) Icon(Icons.Rounded.Check, "已选中", tint = colors.primary)
                    }
                }
            }
        }
    }
}
