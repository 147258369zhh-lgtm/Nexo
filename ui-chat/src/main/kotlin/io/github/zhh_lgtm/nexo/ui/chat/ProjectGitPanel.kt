package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class GitRequest(val action: String, val label: String, val argument: String = "")

@Composable
internal fun ProjectGitPanel(
    status: String, patch: String, snapshot: String?, details: String,
    value: String, onValue: (String) -> Unit, busy: Boolean, branches: String,
    account: String?, onAccount: () -> Unit, onAction: (String, String, String) -> Unit,
) {
    var pending by remember { mutableStateOf<GitRequest?>(null) }
    var showBranches by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val changes = remember(status, patch) { projectChanges(status, patch) }
    val branchRows = remember(branches) { projectBranches(branches) }
    val gitState = projectGitState(status)
    Row(Modifier.fillMaxWidth().clickable(enabled = !busy, role = Role.Button, onClick = onAccount)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("GitHub 账号", Modifier.weight(1f), style = MiuixTheme.textStyles.body2)
        NexoSingleLineText(account ?: "登录 / 绑定", Modifier.weight(1f), color = colors.primary,
            style = MiuixTheme.textStyles.footnote1)
        Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp))
    }
    NexoHairlineDivider(thickness = 0.5.dp)
    Text(when (gitState) {
        ProjectGitState.UBUNTU_NOT_READY -> "请先在系统与环境中安装或启动 Ubuntu。"
        ProjectGitState.NOT_REPOSITORY -> "当前目录尚未初始化 Git 仓库。"
        ProjectGitState.LOADING -> "正在检查 Git 状态…"
        else -> status.lineSequence().firstOrNull().orEmpty()
    },
        style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
    if (details.isNotBlank()) Text(details, style = MiuixTheme.textStyles.footnote1)
    if (gitState == ProjectGitState.REPOSITORY) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WorkflowButton("分支", Modifier.weight(1f), primary = false, enabled = !busy) {
                showBranches = !showBranches
                if (showBranches) onAction("branches", "", "")
            }
            WorkflowButton("拉取", Modifier.weight(1f), primary = false, enabled = !busy) { pending = GitRequest("pull", "拉取") }
            WorkflowButton("推送", Modifier.weight(1f), primary = false, enabled = !busy) { pending = GitRequest("push", "推送") }
        }
        if (showBranches) {
            if (!busy && branchRows.isEmpty()) Text("暂无分支", style = MiuixTheme.textStyles.footnote1)
            branchRows.forEach { (name, current) ->
                NexoSingleLineText(if (current) "$name · 当前" else name, Modifier.fillMaxWidth()
                    .clickable(enabled = !busy && !current) { pending = GitRequest("checkout", "切换至 $name", name) }
                    .padding(vertical = 13.dp), color = if (current) colors.onSurface else colors.primary)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WorkflowButton("新建分支", Modifier.weight(1f), primary = false, enabled = !busy) {
                pending = GitRequest("create_branch", "新建分支")
            }
            WorkflowButton("创建 PR", Modifier.weight(1f), primary = false, enabled = !busy) {
                pending = GitRequest("create_pull_request", "创建 PR")
            }
        }
        NexoHairlineDivider(thickness = 0.5.dp)
        Text("提交说明", style = MiuixTheme.textStyles.body2)
        ProjectField(value, onValue, "概括本次变更", multiline = true)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WorkflowButton("暂存全部", Modifier.weight(1f), primary = false, enabled = !busy) { pending = GitRequest("stage", "暂存全部变更") }
            WorkflowButton("生成说明", Modifier.weight(1f), primary = false, enabled = !busy) { pending = GitRequest("generate", "生成说明") }
            WorkflowButton("提交", Modifier.weight(1f), enabled = !busy && value.isNotBlank()) {
                pending = GitRequest("commit", "提交暂存内容", value)
            }
        }
        NexoHairlineDivider(thickness = 0.5.dp)
        Text("文件变更 (" + changes.size + ")", style = MiuixTheme.textStyles.body2)
        changes.forEach { change ->
            key(change.path) {
                var expanded by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(change.kind, color = if (change.kind == "D") colors.error else colors.primary)
                    NexoSingleLineText(change.path, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1)
                    Text(if (change.diff.isBlank()) "详情" else "+${change.added}  −${change.removed}",
                        style = MiuixTheme.textStyles.footnote2)
                }
                if (expanded) Text(change.diff.ifBlank { "暂无文本差异，新增文件请先暂存" },
                    style = MiuixTheme.textStyles.footnote2)
            }
        }
    } else if (gitState == ProjectGitState.NOT_REPOSITORY) {
        WorkflowButton("初始化 Git", Modifier.fillMaxWidth(), enabled = !busy) { pending = GitRequest("init", "初始化 Git") }
    }
    if (snapshot != null) WorkflowButton("恢复操作前快照", Modifier.fillMaxWidth(), primary = false, enabled = !busy) {
        pending = GitRequest("restore_snapshot", "恢复快照", snapshot)
    }
    pending?.let { request ->
        GitConfirmation(request, busy, { pending = null }) { arg, body ->
            pending = null
            showBranches = false
            onAction(request.action, arg, body)
        }
    }
}

@Composable
private fun GitConfirmation(request: GitRequest, busy: Boolean, dismiss: () -> Unit, send: (String, String) -> Unit) {
    val pr = request.action == "create_pull_request"
    val needsInput = pr || request.action == "create_branch"
    var argument by remember(request) { mutableStateOf(request.argument) }
    var body by remember(request) { mutableStateOf("") }
    ConversationProjectDialog(true, request.label, dismiss) {
        if (needsInput) ProjectField(argument, { argument = it }, if (pr) "PR 标题" else "分支名称")
        if (pr) ProjectField(body, { body = it }, "变更说明", multiline = true)
        Text(when (request.action) {
            "restore_snapshot" -> "将覆盖共享目录中快照已有的文件，保留暂存区和之后新增的文件。"
            "generate" -> "将变更文件名和行数统计发送给当前模型。"
            "push", "create_pull_request" -> "此操作会写入 GitHub 远端仓库。"
            else -> "此操作会修改所有项目会话共享的仓库。"
        }, style = MiuixTheme.textStyles.footnote1)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkflowButton("取消", Modifier.weight(1f), primary = false, onClick = dismiss)
            WorkflowButton("确认", Modifier.weight(1f), enabled = !busy && (!needsInput || argument.isNotBlank())) {
                send(argument.trim(), body)
            }
        }
    }
}
