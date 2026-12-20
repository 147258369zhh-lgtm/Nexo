package io.github.mangi.nexo.ui.screens.prompt

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.prompt.PromptPresetKind
import io.github.mangi.nexo.agent.prompt.PromptPresetReference
import io.github.mangi.nexo.agent.prompt.PromptPresetResources
import io.github.mangi.nexo.application.prompt.promptPresetAccess
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun WorkflowMode.presetTitle(): String = when (this) {
    WorkflowMode.SIMPLE -> "简单模式"
    WorkflowMode.CHAT -> "普通会话"
    WorkflowMode.PLAN -> "计划模式"
    WorkflowMode.GOAL -> "持久目标"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PromptPresetResourcesEditor(value: PromptPresetResources, onChange: (PromptPresetResources) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    var picking by rememberSaveable { mutableStateOf(PromptPresetKind.FILE) }
    var replaceAt by rememberSaveable { mutableStateOf(-1) }
    var editingUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var tools by rememberSaveable { mutableStateOf(value.recommendedTools.joinToString(", ")) }
    fun save(ref: PromptPresetReference) {
        val refs = current.references.toMutableList()
        val index = if (ref.kind == PromptPresetKind.OUTPUT) refs.indexOfFirst { it.kind == ref.kind } else replaceAt
        if (index in refs.indices && refs[index].kind == ref.kind) refs[index] = ref else refs.add(ref)
        val seen = mutableSetOf<Pair<PromptPresetKind, String>>()
        change(current.copy(references = refs.filter { it.missing || seen.add(it.kind to it.location) }))
        notice = null
        replaceAt = -1
        editingUrl = null
    }
    fun receive(uri: Uri?) {
        if (uri == null) return
        scope.launch {
            try {
                save(promptPresetAccess.pick(context, picking, uri))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                notice = "无法保留访问权限，请重新选择"
            }
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), ::receive)
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::receive)
    fun choose(kind: PromptPresetKind, index: Int = -1) {
        picking = kind
        replaceAt = index
        notice = null
        editingUrl = null
        when (kind) {
            PromptPresetKind.FILE -> pickFile.launch(arrayOf("*/*"))
            PromptPresetKind.FOLDER, PromptPresetKind.OUTPUT -> pickFolder.launch(null)
            PromptPresetKind.WEB -> editingUrl = value.references.getOrNull(index)?.location.orEmpty()
        }
    }
    val colors = MiuixTheme.colorScheme
    val spacing = Arrangement.spacedBy(8.dp)
    Column {
        NexoSettingsSmallTitle("会话模板")
        NexoSettingsCard(
            modifier = Modifier.fillMaxWidth().padding(horizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal),
            insideMargin = PaddingValues(0.dp),
        ) {
            NexoSettingsDropdownPreference(
                title = "默认模式",
                items = listOf("沿用会话") + WorkflowMode.entries.map { it.presetTitle() },
                selectedIndex = (value.mode?.ordinal ?: -1) + 1,
                onSelectedIndexChange = { onChange(value.copy(defaultMode = WorkflowMode.entries.getOrNull(it - 1)?.name)) },
            )
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NexoTextField(value = value.requirements, onValueChange = { onChange(value.copy(requirements = it)) },
                    label = "固定要求", modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 6)
                FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing) {
                    PromptPresetKind.entries.forEach { kind ->
                        NexoChoiceChip("+ " + kind.title, editingUrl != null && kind == PromptPresetKind.WEB, { choose(kind) })
                    }
                }
                editingUrl?.let { address ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = spacing) {
                        NexoTextField(value = address, onValueChange = { editingUrl = it }, label = "https://",
                            singleLine = true, modifier = Modifier.weight(1f))
                        NexoChoiceChip("确认", true, {
                            val url = address.trim()
                            save(PromptPresetReference(PromptPresetKind.WEB, java.net.URI(url).host, url))
                        }, enabled = PromptPresetReference.validWeb(address.trim()))
                        NexoGlassIconButton(onClick = { editingUrl = null }, elevated = false) {
                            Icon(Icons.Rounded.Close, "取消网页")
                        }
                    }
                }
                value.references.forEachIndexed { index, ref ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = spacing) {
                        Column(Modifier.weight(1f).clickable { choose(ref.kind, index) }.padding(vertical = 4.dp)) {
                            Text(ref.kind.title, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
                            Text(when {
                                ref.missing -> "重新选择"
                                ref.kind == PromptPresetKind.WEB -> ref.location
                                else -> ref.label
                            }, color = if (ref.missing) colors.primary else colors.onSurface,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        NexoGlassIconButton(onClick = {
                            editingUrl = null
                            onChange(value.copy(references = value.references.filterIndexed { i, _ -> i != index }))
                        }, elevated = false) { Icon(Icons.Rounded.Close, "移除" + ref.label) }
                    }
                }
                notice?.let { Text(it, color = colors.error, style = MiuixTheme.textStyles.footnote1) }
                NexoTextField(value = tools, onValueChange = { raw ->
                    val ids = PromptPresetResources.parseTools(raw)
                    if (ids.all { PromptPresetResources.validTool(it) }) {
                        tools = raw
                        onChange(value.copy(recommendedTools = ids))
                    }
                }, label = "推荐工具", modifier = Modifier.fillMaxWidth(), maxLines = 3)
                FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing) {
                    listOf("read_file" to "读文件", "list_directory" to "列目录", "grep_files" to "查内容",
                        "web_search" to "搜索网页").forEach { (id, label) ->
                        val active = id in value.recommendedTools
                        NexoChoiceChip(label, active, {
                            val ids = if (active) value.recommendedTools - id else value.recommendedTools + id
                            tools = ids.joinToString(", ")
                            onChange(value.copy(recommendedTools = ids))
                        })
                    }
                }
            }
        }
    }
}
