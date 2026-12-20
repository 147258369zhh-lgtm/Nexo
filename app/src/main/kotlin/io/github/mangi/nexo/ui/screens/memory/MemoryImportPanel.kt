package io.github.mangi.nexo.ui.screens.memory

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.LayeredMemoryImport
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.ui.components.*
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults

private data class NoteImportDestination(val label: String, val scope: AgentMemoryScope, val domain: LayeredMemoryImport.Domain)

@Composable
internal fun MemoryImportPanel(context: Context, onDone: () -> Unit) {
    val coroutine = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<LayeredMemoryImport.Preview?>(null) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var destination by remember { mutableStateOf<NoteImportDestination?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    val projects by produceState(emptyMap<String, String>(), context) {
        value = readMemoryWorkspace {
            ProjectRepository.projects(context).first().associate { "project:${it.id}" to it.name } + NexoMemoryWorkspace.memoryProjectNames(context)
        }.getOrDefault(emptyMap())
    }
    val targets = listOf(
        NoteImportDestination("个人记忆", AgentMemoryScope.GLOBAL, LayeredMemoryImport.Domain.Facts),
        NoteImportDestination("知识与经验", AgentMemoryScope.GLOBAL, LayeredMemoryImport.Domain.Experience),
        NoteImportDestination("绘画经验", AgentMemoryScope.GLOBAL, LayeredMemoryImport.Domain.Drawing),
    ) + projects.map { (key, name) -> NoteImportDestination(name, MemoryAutomationPolicy.parseScope(key), LayeredMemoryImport.Domain.Facts) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true; message = null; done = false; preview = null
        coroutine.launch {
            try { readMemoryWorkspace { LayeredMemoryImport.fromFile(context, uri) }.fold({
                preview = it; selected = it.rows.mapTo(linkedSetOf()) { row -> row.id }
            }, { message = "无法读取这份 Markdown 文件" }) } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MemoryWorkspaceChromeCard {
            DetailListRow("选择 Markdown 文件", icon = NexoIcons.FolderOpen, enabled = !busy) {
                pickFile.launch(arrayOf("text/markdown", "text/plain", "application/octet-stream"))
            }
        }
        val input = preview
        if (!done && input != null && input.rows.isNotEmpty()) {
            MemoryWorkspaceChromeCard {
                val names = listOf("请选择") + targets.map { it.label }
                val current = targets.indexOf(destination) + 1
                DialogChoicePreference("目标", names[current], names, current, enabled = !busy) { destination = targets.getOrNull(it - 1) }
            }
            NexoSettingsSmallTitle("导入内容")
            MemoryWorkspaceChromeCard {
                input.rows.forEach { row ->
                    NexoSettingsSwitchPreference(checked = row.id in selected, enabled = !busy, title = row.topic,
                        summary = row.content.lineSequence().firstOrNull()?.take(100), onCheckedChange = { checked ->
                            selected = if (checked) selected + row.id else selected - row.id
                        })
                }
            }
            NexoTextButton("导入 ${selected.size} 条", enabled = !busy && selected.isNotEmpty() && destination != null,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = importNotes@{
                    val target = destination ?: return@importNotes
                    busy = true
                    coroutine.launch {
                        try {
                            readMemoryWorkspace { LayeredMemoryImport.commit(context, target.scope, input, selected, target.domain) }.fold({
                                message = "已导入 ${it.imported} 条 · 跳过 ${it.duplicate + it.rejected + input.skipped} 条"
                                done = true
                            }, { message = if (it.message == "MEMORY_DISABLED") "记忆已关闭" else "导入失败，未修改现有记忆" })
                        } finally { busy = false }
                    }
                })
        } else if (input != null && !done) MemoryWorkspaceCaption("没有可导入的条目")
        message?.let { MemoryWorkspaceCaption(it) }
        if (done) NexoTextButton("完成", onClick = onDone, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            colors = ButtonDefaults.textButtonColorsPrimary())
    }
}
