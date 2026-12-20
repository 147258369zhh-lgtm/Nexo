package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class ProjectFileRow(val path: String, val directory: Boolean)

@Composable
fun ProjectWorkbenchPanel(
    projectName: String,
    directory: String,
    files: List<ProjectFileRow>,
    gitStatus: String,
    gitDiff: String,
    snapshot: String?,
    details: String,
    generatedSubject: String?,
    error: String?,
    busy: Boolean,
    onBack: () -> Unit,
    onDirectoryUp: () -> Unit,
    onFile: (ProjectFileRow) -> Unit,
    onSessionFiles: () -> Unit,
    onGitAction: (String, String) -> Unit,
    terminal: @Composable () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf("") }
    LaunchedEffect(generatedSubject) { if (generatedSubject != null) draft = generatedSubject }
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("返回", Modifier.clickable(onClick = onBack).padding(8.dp), color = colors.primary)
            NexoSingleLineText(projectName, Modifier.weight(1f), active = true, style = MiuixTheme.textStyles.title3)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            listOf("文件树", "Git 版本", "终端与预览").forEachIndexed { index, label ->
                Text(label, Modifier.clickable { tab = index }.padding(vertical = 12.dp, horizontal = 4.dp),
                    color = if (tab == index) colors.primary else colors.onSurface)
            }
        }
        error?.let { Text(it, color = colors.onSurfaceVariantSummary) }
        if (tab == 0) androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f)) {
            item {
                ActionLink("会话文件", true, onSessionFiles)
                if (directory.isNotEmpty()) ActionLink("上一级", true, onDirectoryUp)
                NexoSingleLineText(directory.ifEmpty { "/" }, Modifier.fillMaxWidth(), style = MiuixTheme.textStyles.footnote2)
                if (files.isEmpty()) Text("暂无文件", style = MiuixTheme.textStyles.footnote1)
            }
            items(files.size, key = { files[it].path }) { index ->
                val file = files[index]
                NexoSingleLineText((if (file.directory) "▸ " else "") + file.path.substringAfterLast('/'),
                    Modifier.fillMaxWidth().clickable { onFile(file) }.padding(12.dp), style = MiuixTheme.textStyles.body2)
            }
        }
        if (tab == 1) Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ProjectGitPanel(gitStatus, gitDiff, snapshot, details, draft, { draft = it }, busy, onGitAction)
        }
        if (tab == 2) Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { terminal() }
    }
}

@Composable
private fun ProjectGitPanel(
    status: String,
    patch: String,
    snapshot: String?,
    details: String,
    value: String,
    onValue: (String) -> Unit,
    busy: Boolean,
    onAction: (String, String) -> Unit,
) {
    var pending by remember(status, snapshot, value) { mutableStateOf<String?>(null) }
    val colors = MiuixTheme.colorScheme
    Text(status.ifBlank { "正在检查 Git…" }, style = MiuixTheme.textStyles.footnote1)
    if (patch.isNotEmpty()) {
        val edit = remember(patch) {
            val lines = patch.lines()
            ProjectEditUi(lines.count { it.startsWith("+") && !it.startsWith("+++ ") },
                lines.count { it.startsWith("-") && !it.startsWith("--- ") }, patch, false)
        }
        ProjectEditCounts(edit)
        ProjectPatch(patch)
    }
    if (details.isNotBlank()) Text(details, style = MiuixTheme.textStyles.footnote2)
    Text("分支名、提交说明或 PR 标题", Modifier.padding(top = 12.dp), style = MiuixTheme.textStyles.footnote2)
    BasicTextField(value, onValue, Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 10.dp),
        enabled = !busy, textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface), singleLine = true,
        decorationBox = { editor ->
            Box {
                if (value.isEmpty()) Text("输入内容", color = colors.onSurfaceVariantSummary)
                editor()
            }
        })
    if (busy) Text("正在执行…", color = colors.onSurfaceVariantSummary)
    val actions = listOf("刷新" to "refresh", "分支列表" to "branches", "切换分支" to "checkout",
        "初始化 Git" to "init", "暂存全部变更" to "stage", "AI 生成提交说明" to "generate",
        "提交暂存内容" to "commit", "拉取" to "pull", "推送" to "push", "创建 PR" to "create_pull_request",
        "恢复最近的操作前快照" to "restore_snapshot")
    actions.forEach { (label, action) ->
        val enabled = !busy && when (action) {
            "checkout", "commit", "create_pull_request" -> value.isNotBlank()
            "restore_snapshot" -> snapshot != null
            "init" -> !status.startsWith("##")
            else -> true
        }
        if (pending == action) {
            val note = when (action) {
                "restore_snapshot" -> "将覆盖共享目录中快照已有的文件。保留暂存区和之后新增的文件。"
                "generate" -> "把变更文件名和行数统计发送给当前模型，生成可编辑的提交说明。"
                "push", "create_pull_request" -> "此操作将写入 GitHub 远端仓库。"
                else -> "此操作会修改所有项目会话共享的仓库。"
            }
            Text(note, style = MiuixTheme.textStyles.footnote1)
            Row {
                Box(Modifier.weight(1f)) { ActionLink("取消", true) { pending = null } }
                Box(Modifier.weight(2f)) { ActionLink("确认$label", enabled) {
                    pending = null
                    onAction(action, if (action == "restore_snapshot") snapshot.orEmpty() else value)
                } }
            }
        } else ActionLink(label, enabled) {
            if (action == "refresh" || action == "branches") onAction(action, "") else pending = action
        }
    }
}

@Composable
private fun ActionLink(label: String, enabled: Boolean, action: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    NexoSingleLineText(label, Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = action).padding(vertical = 14.dp),
        color = if (enabled) colors.primary else colors.onSurfaceVariantSummary, style = MiuixTheme.textStyles.body2)
}
