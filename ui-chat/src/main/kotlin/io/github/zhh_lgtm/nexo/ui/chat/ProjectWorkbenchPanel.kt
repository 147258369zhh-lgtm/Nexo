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

data class ProjectFileRow(val path: String, val directory: Boolean, val bytes: Long? = null)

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
    onGitAction: (String, String, String) -> Unit,
    branches: String,
    account: String?,
    onAccount: () -> Unit,
    terminal: @Composable () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf("") }
    LaunchedEffect(generatedSubject) { if (generatedSubject != null) draft = generatedSubject }
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val branchBadge = remember(gitStatus) { parseBranchBadge(gitStatus) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .navigationBarsPadding().imePadding()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Top Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(tokens.surface.nestedWell)
                    .clickable(role = Role.Button, onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = NexoIcons.MirroredArrowBack,
                    contentDescription = "返回",
                    tint = colors.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                NexoSingleLineText(
                    text = projectName,
                    active = true,
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                if (branchBadge != null) {
                    NexoSingleLineText(
                        text = branchBadge,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(tokens.surface.nestedWell)
                    .clickable(enabled = !busy, role = Role.Button) { onGitAction("refresh", "", "") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = NexoIcons.Refresh,
                    contentDescription = "刷新",
                    tint = if (busy) colors.onSurfaceVariantSummary.copy(alpha = 0.45f) else colors.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // 2. Segmented Pill Tabs
        val tabBarShape = RoundedCornerShape(14.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(tabBarShape)
                .background(tokens.surface.nestedWell, tabBarShape)

                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(
                Triple("文件", NexoIcons.OutlineFolder, 0),
                Triple("Git", NexoIcons.Code, 1),
                Triple("终端", NexoIcons.Terminal, 2),
            ).forEach { (label, icon, index) ->
                val active = tab == index
                val segShape = RoundedCornerShape(11.dp)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(segShape)
                        .background(if (active) tokens.surface.cardElevated else androidx.compose.ui.graphics.Color.Transparent, segShape)
                        .clickable(role = Role.Tab) { tab = index },
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (active) colors.primary else colors.onSurfaceVariantSummary,
                    )
                    NexoSingleLineText(
                        text = label,
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (active) colors.primary else colors.onSurfaceVariantSummary,
                    )
                }
            }
        }

        // 3. Error Banner (if any)
        error?.takeIf(String::isNotBlank)?.let { message ->
            val errShape = RoundedCornerShape(12.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(errShape)
                    .background(colors.error.copy(alpha = 0.10f), errShape)

                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(NexoIcons.ErrorOutline, contentDescription = null, tint = colors.error, modifier = Modifier.size(16.dp))
                Text(
                    text = message,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 4. Tab Content
        when (tab) {
            0 -> ProjectFilesTab(
                directory = directory,
                files = files,
                onDirectoryUp = onDirectoryUp,
                onFile = onFile,
                onSessionFiles = onSessionFiles,
                onTerminal = { tab = 2 },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            1 -> Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ProjectGitPanel(
                    status = gitStatus,
                    patch = gitDiff,
                    snapshot = snapshot,
                    details = details,
                    value = draft,
                    onValue = { draft = it },
                    busy = busy,
                    onAction = onGitAction, branches = branches, account = account, onAccount = onAccount,
                )
                Spacer(Modifier.height(12.dp))
            }
            else -> Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                terminal()
            }
        }
    }
}

@Composable
private fun ProjectFilesTab(
    directory: String,
    files: List<ProjectFileRow>,
    onDirectoryUp: () -> Unit,
    onFile: (ProjectFileRow) -> Unit,
    onSessionFiles: () -> Unit,
    onTerminal: () -> Unit,
    modifier: Modifier,
) {
    var query by remember(directory) { mutableStateOf("") }
    val rows = remember(files, query) { filterProjectFiles(files, query) }
    val colors = MiuixTheme.colorScheme
    Column(modifier) {
        ProjectField(query, { query = it }, "搜索当前目录的文件名")
        Row(verticalAlignment = Alignment.CenterVertically) {
            NexoSingleLineText(if (directory.isEmpty()) "/" else "↑ /$directory",
                Modifier.weight(1f).clickable(enabled = directory.isNotEmpty(), onClick = onDirectoryUp)
                    .padding(vertical = 14.dp), style = MiuixTheme.textStyles.footnote1)
            ProjectLink("会话文件", onSessionFiles)
            ProjectLink("在终端打开", onTerminal)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (rows.isEmpty()) item { Text(if (query.isBlank()) "目录为空" else "没有匹配的文件") }
            items(rows, key = { it.path }) { file ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onFile(file) }
                    .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(if (file.directory) NexoIcons.OutlineFolder else NexoIcons.Description, null,
                        Modifier.size(17.dp), tint = if (file.directory) colors.primary else colors.onSurfaceVariantSummary)
                    NexoSingleLineText(file.path.substringAfterLast('/'), Modifier.weight(1f), style = MiuixTheme.textStyles.body2)
                    Text(file.sizeLabel(), style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                }
                NexoHairlineDivider(startInset = 27.dp, thickness = 0.5.dp)
            }
        }
    }
}

@Composable
internal fun ProjectField(value: String, change: (String) -> Unit, hint: String, multiline: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    BasicTextField(value, change,
        Modifier.fillMaxWidth().background(LocalNexoThemeTokens.current.surface.nestedWell, RoundedCornerShape(12.dp))
            .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        singleLine = !multiline, maxLines = if (multiline) 6 else 1,
        textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
        decorationBox = { input ->
            Box {
                if (value.isEmpty()) Text(hint, style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
                input()
            }
        })
}

@Composable
internal fun ProjectLink(label: String, click: () -> Unit) {
    Box(Modifier.clickable(role = Role.Button, onClick = click).heightIn(min = 44.dp).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center) {
        Text(label, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
    }
}

private fun parseBranchBadge(status: String): String? {
    val firstLine = status.lineSequence().firstOrNull()?.trim().orEmpty()
    if (!firstLine.startsWith("##")) return null
    val branch = firstLine.removePrefix("##").trim().substringBefore("...").trim()
    return branch.takeIf(String::isNotBlank)?.let { "分支：$it" }
}
