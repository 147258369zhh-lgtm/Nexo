package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.ui.components.*
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class MemoryWorkspacePage(val title: String) {
    Home("记忆与自学习"), Persona("人格设定"), Roles("角色档案"), Layer("分层记忆"), Project("项目记忆"),
    Learning("自学习"), Skills("Skill 进化与版本"), Sources("历史与导入"), Document("旧 MEMORY.md"), Import("导入记忆"),
    Settings("自动学习设置"), Library("全部记忆"), Review("待确认记忆"), Usage("使用记录"), Jobs("写入动态"),
}

internal enum class MemoryWorkspaceLayer(val title: String, val summary: String, val icon: ImageVector) {
    Personal("个人长期记忆", "长期事实、偏好与身份设定", NexoIcons.PersonOutline),
    Project("项目记忆", "按项目沉淀架构、约定与结论", NexoIcons.FolderOpen),
    Episodic("情景与事件", "每日情景胶囊与重要时间线事件", NexoIcons.EventNote),
    Working("工作与经验", "会话上下文、任务进展与可复用经验", NexoIcons.Lightbulb),
}

internal fun memoryWorkspaceScopeType(key: String): AgentMemoryScopeType? = when (key) {
    "global" -> AgentMemoryScopeType.GLOBAL
    else -> AgentMemoryScope.fromPath(key.substringBefore(':'), key.substringAfter(':', ""))?.type
}

/**
 * Unified CoALA 4-tier classifier using both `scope` and `layer`/`domain`/`tier`:
 * 1. Personal (`个人长期记忆`): global durable facts/preferences/identity/knowledge
 * 2. Project (`项目记忆`): `project:*` scope OR `layer == "project"` OR `domain == "project"`
 * 3. Episodic (`情景与事件`): `layer == "episodic"` OR global `event`/`l3_event`
 * 4. Working (`工作与经验`): active session/meeting/task working notes + procedural `experience` lessons
 */
internal fun MemoryEntry.workspaceLayer(): MemoryWorkspaceLayer? {
    val scopeType = memoryWorkspaceScopeType(scope) ?: return null
    val normLayer = layer.trim().lowercase()
    val normDomain = domain.trim().lowercase()
    val normTier = tier.trim().lowercase()
    return when {
        normLayer == LayeredMemoryRouting.EXPERIENCE || normDomain == MemoryDomain.EXPERIENCE.wire ->
            MemoryWorkspaceLayer.Working
        normLayer == LayeredMemoryRouting.EPISODIC ||
            (scopeType == AgentMemoryScopeType.GLOBAL &&
                (normDomain == MemoryDomain.EVENT.wire || normTier == MemoryTier.L3_EVENT.wire) &&
                normLayer != "working" && normLayer != "task") ->
            MemoryWorkspaceLayer.Episodic
        scopeType == AgentMemoryScopeType.PROJECT ||
            normLayer == "project" ||
            normDomain == MemoryDomain.PROJECT.wire ->
            MemoryWorkspaceLayer.Project
        normLayer == "working" || normLayer == "task" ||
            scopeType in setOf(AgentMemoryScopeType.CONVERSATION, AgentMemoryScopeType.MEETING, AgentMemoryScopeType.TASK) ->
            MemoryWorkspaceLayer.Working
        scopeType == AgentMemoryScopeType.GLOBAL ->
            MemoryWorkspaceLayer.Personal
        else -> MemoryWorkspaceLayer.Working
    }
}

internal suspend fun <T> readMemoryWorkspace(block: suspend () -> T): Result<T> = try {
    Result.success(withContext(Dispatchers.IO) { block() })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

private const val DEFAULT_PERSONA_TITLE = "Nexo 默认人格"

internal fun LazyListScope.memoryWorkspaceHome(
    persona: Result<String>?,
    layers: Result<Map<MemoryWorkspaceLayer, List<MemoryEntry>>>?,
    feedback: Result<List<NexoMemoryWorkspace.Feedback>>?,
    navigate: (MemoryWorkspacePage) -> Unit,
    openLayer: (MemoryWorkspaceLayer) -> Unit,
) {
    item("home_layers") {
        NexoSettingsSmallTitle("分层记忆")
        MemoryWorkspaceChromeCard {
            val groups = layers?.getOrNull()
            MemoryWorkspaceLayer.entries.forEachIndexed { index, layer ->
                if (index > 0) MemoryWorkspaceDivider()
                val count = groups?.get(layer).orEmpty().size
                val summary = if (groups == null) layer.summary else "${layer.summary} · $count 条"
                DetailListRow(layer.title, summary, layer.icon,
                    tone = NexoIconTone.MEMORY, onClick = { openLayer(layer) })
            }
        }
        when {
            layers == null -> MemoryWorkspaceCaption("正在读取记忆…")
            layers.isFailure -> MemoryWorkspaceCaption("记忆读取失败，可打开分层页面重试。")
            else -> Unit
        }
    }
    item("home_persona") {
        NexoSettingsSmallTitle("人格设定")
        MemoryWorkspaceChromeCard {
            DetailListRow(DEFAULT_PERSONA_TITLE, personaSummary(persona), NexoIcons.PersonOutline,
                tone = NexoIconTone.MEMORY, onClick = { navigate(MemoryWorkspacePage.Persona) })
        }
    }
    item("home_learning") {
        NexoSettingsSmallTitle("自学习")
        MemoryWorkspaceChromeCard {
            DetailListRow("Skill 进化与版本", "演进提案与版本历史", NexoIcons.AutoAwesome,
                tone = NexoIconTone.MEMORY, onClick = { navigate(MemoryWorkspacePage.Skills) })
            MemoryWorkspaceDivider()
            DetailListRow("学习动态", when {
                feedback == null -> "正在读取…"
                feedback.isFailure -> "反馈暂不可读"
                else -> feedback.getOrNull()?.firstOrNull()?.title ?: "暂无任务反馈"
            }, NexoIcons.Feedback, tone = NexoIconTone.MEMORY,
                onClick = { navigate(MemoryWorkspacePage.Learning) })
        }
    }
    item("home_sources") {
        MemoryWorkspaceChromeCard {
            DetailListRow(MemoryWorkspacePage.Sources.title, icon = NexoIcons.History,
                tone = NexoIconTone.MEMORY, onClick = { navigate(MemoryWorkspacePage.Sources) })
        }
    }
}

internal fun LazyListScope.memoryWorkspaceLayer(
    layer: MemoryWorkspaceLayer,
    rows: Result<List<MemoryEntry>>?,
    names: Map<String, String>,
    selectProject: ((String) -> Unit)?,
    openEntry: (MemoryEntry) -> Unit,
    retry: () -> Unit,
    projectKeys: Set<String> = emptySet(),
) {
    val entries = rows?.getOrNull().orEmpty()
    if (selectProject != null && rows?.isSuccess == true && (projectKeys.isNotEmpty() || entries.isNotEmpty())) {
        val groups = entries.groupBy { it.scope }
        // Display titles are not identities. Projects with the same name remain independent.
        val keys = (groups.keys + projectKeys).toList()
        items(keys, key = { "project:$it" }) { scope ->
            val scopedEntries = groups[scope].orEmpty()
            MemoryWorkspaceCard {
                DetailListRow(memoryScopeName(scope, names), scopedEntries.firstOrNull()?.topic,
                    layer.icon, value = "${scopedEntries.size} 条", tone = NexoIconTone.MEMORY, onClick = { selectProject(scope) })
            }
        }
    } else if (entries.isEmpty()) {
        item("layer_empty") {
            MemoryWorkspaceCard {
                ListEmptyState(title = when {
                    rows == null -> "正在读取…"
                    rows.isFailure -> "记忆读取失败"
                    else -> "这一层暂时没有记忆"
                }, icon = layer.icon)
                if (rows?.isFailure == true) MemoryWorkspaceButton("重试", retry)
            }
        }
    } else {
        items(entries, key = { "layer:${it.id}" }) { entry ->
            MemoryWorkspaceCard {
                DetailListRow(entry.topic, "${memoryScopeName(entry.scope, names)} · ${memoryDate(entry.updatedAt)}",
                    layer.icon, preview = entry.content, tone = NexoIconTone.MEMORY, onClick = { openEntry(entry) })
            }
        }
    }
}

internal fun LazyListScope.memoryWorkspaceLearning(
    latestExperience: MemoryEntry?,
    feedback: Result<List<NexoMemoryWorkspace.Feedback>>?,
    names: Map<String, String>,
    navigate: (MemoryWorkspacePage) -> Unit,
    openExperience: () -> Unit,
    retry: () -> Unit,
) {
    item("learning_intro") { MemoryWorkspaceCaption("从实际使用中积累经验与方法") }
    item("learning_skills") {
        NexoSettingsSmallTitle("Skill 进化与版本")
        MemoryWorkspaceCard {
            DetailListRow("查看 Skill 进化与版本", "查看自学与已安装 Skill 的版本演进与历史回滚", NexoIcons.AutoAwesome,
                tone = NexoIconTone.MEMORY, onClick = { navigate(MemoryWorkspacePage.Skills) })
        }
    }
    item("learning_experience") {
        NexoSettingsSmallTitle("经验记忆")
        MemoryWorkspaceCard {
            DetailListRow("打开经验记忆", latestExperience?.topic ?: "查看学到的经验和适用范围",
                MemoryWorkspaceLayer.Working.icon, tone = NexoIconTone.MEMORY, onClick = openExperience)
        }
    }
    item("learning_feedback_title") { NexoSettingsSmallTitle("反馈记录") }
    val events = feedback?.getOrNull().orEmpty()
    if (events.isEmpty()) {
        item("learning_feedback_empty") {
            MemoryWorkspaceCard {
                ListEmptyState(title = when {
                    feedback == null -> "正在读取…"
                    feedback.isFailure -> "反馈读取失败"
                    else -> "暂无任务反馈"
                }, summary = "有记录的任务反馈会显示在这里。", icon = NexoIcons.Feedback)
                if (feedback?.isFailure == true) MemoryWorkspaceButton("重试", retry)
            }
        }
    } else {
        itemsIndexed(
            items = events,
            key = { index, event -> "feedback:$index:${event.scope}:${event.updatedAt}:${event.title.hashCode()}" },
        ) { _, event ->
            MemoryWorkspaceCard {
                DetailListRow(event.title, "${memoryScopeName(event.scope, names)} · ${memoryDate(event.updatedAt)}",
                    NexoIcons.Feedback, tone = NexoIconTone.MEMORY)
            }
        }
    }
}

@Composable
internal fun MemoryWorkspacePersona(
    persona: Result<String>?,
    retry: () -> Unit,
    save: suspend (String) -> Result<Boolean>,
    openRoles: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val canSave = !saving && persona?.isSuccess == true && draft.trim() != persona.getOrNull()
    MemoryWorkspaceCaption("设置 Nexo 在普通会话中的表达方式，不改变记忆、权限或工具。")
    MemoryWorkspaceCard {
        DetailListRow(DEFAULT_PERSONA_TITLE, icon = NexoIcons.PersonOutline, tone = NexoIconTone.MEMORY)
        MemoryWorkspaceCaption(personaSummary(persona))
        if (persona?.isSuccess == true) {
            MemoryWorkspaceButton("编辑默认人格") {
                draft = persona.getOrNull().orEmpty()
                error = false
                editing = true
            }
        } else if (persona?.isFailure == true) MemoryWorkspaceButton("重试", retry)
    }
    NexoSettingsSmallTitle("角色档案")
    MemoryWorkspaceCard {
        DetailListRow("角色人格与剧情", "与普通会话分开查看", NexoIcons.Face,
            tone = NexoIconTone.MEMORY, onClick = openRoles)
    }
    NexoWindowDialog(show = editing, title = "编辑默认人格", onDismissRequest = { if (!saving) editing = false }) {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            NexoTextField(value = draft, onValueChange = { draft = it; error = false }, label = "表达方式",
                enabled = !saving, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
            MemoryWorkspaceCaption("留空可恢复默认表达方式。")
            if (error) Text("人格设定未保存，请检查内容后重试。", style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
        }
        MiuixDialogActions(confirmText = if (saving) "正在保存…" else "保存修改", cancelText = "取消",
            confirmEnabled = canSave, cancelEnabled = !saving,
            onCancel = { editing = false }, onConfirm = {
                if (canSave && !saving) {
                    val text = draft.trim()
                    saving = true
                    scope.launch {
                        try {
                            if (save(text).getOrDefault(false)) editing = false else error = true
                        } finally { saving = false }
                    }
                }
            })
    }
}

internal fun LazyListScope.memoryWorkspaceRoles(characters: Map<String, String>, open: (String) -> Unit) {
    item("roles_intro") { MemoryWorkspaceCaption("角色记忆与 Nexo 的默认人格分开管理。") }
    if (characters.isEmpty()) item("roles_empty") {
        MemoryWorkspaceCard {
            ListEmptyState(title = "暂无角色档案", summary = "已有角色会显示在这里。", icon = NexoIcons.Face)
        }
    }
    items(characters.entries.toList(), key = { "role:${it.key}" }) { (id, name) ->
        MemoryWorkspaceCard {
            DetailListRow(name, "查看角色记忆", NexoIcons.Face, tone = NexoIconTone.MEMORY, onClick = { open(id) })
        }
    }
}

internal fun LazyListScope.memoryWorkspaceSources(
    openDocument: () -> Unit,
    openImport: () -> Unit,
) {
    item("sources_existing") {
        MemoryWorkspaceChromeCard {
            DetailListRow(MemoryWorkspacePage.Document.title, "只读档案", NexoIcons.Description,
                tone = NexoIconTone.MEMORY, onClick = openDocument)
            MemoryWorkspaceDivider()
            DetailListRow(MemoryWorkspacePage.Import.title, "从历史文档或 Markdown 导入", NexoIcons.FileUpload,
                tone = NexoIconTone.MEMORY, onClick = openImport)
        }
    }
}

@Composable
internal fun MemoryWorkspaceCaption(text: String) {
    Text(text, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

@Composable
private fun MemoryWorkspaceCard(content: @Composable ColumnScope.() -> Unit) {
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        insideMargin = PaddingValues(0.dp), content = content)
}

@Composable
private fun MemoryWorkspaceDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = MiuixTheme.colorScheme.dividerLine.copy(alpha = .55f))
}

@Composable
internal fun MemoryWorkspaceButton(text: String, action: () -> Unit) {
    NexoTextButton(text, onClick = action, colors = ButtonDefaults.textButtonColorsPrimary(),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
}

private fun personaSummary(persona: Result<String>?): String = when {
    persona == null -> "正在读取…"
    persona.isFailure -> "人格设定暂不可读"
    else -> persona.getOrNull()?.takeIf { it.isNotBlank() } ?: "使用默认表达方式"
}
