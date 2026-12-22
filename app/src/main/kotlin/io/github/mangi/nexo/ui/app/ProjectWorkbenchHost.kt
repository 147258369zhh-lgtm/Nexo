package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.fork.projects.*
import io.github.mangi.nexo.agent.runtime.ProjectGitAccounts
import io.github.mangi.nexo.ui.components.GitHubLoginHost
import io.github.mangi.nexo.ui.screens.projects.ProjectWorkingCopiesDialog
import io.github.mangi.nexo.ui.components.ProjectFilePreview
import io.github.mangi.nexo.ui.screens.conversations.ConversationInsightsScreen
import io.github.zhh_lgtm.nexo.ui.chat.ProjectFileRow
import io.github.zhh_lgtm.nexo.ui.chat.ProjectWorkbenchPanel
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectWorkbenchHost(conversationId: String, project: ProjectEntity, modelId: String?, onBack: () -> Unit, onArtifactClick: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    key(conversationId, project.id) {
        val scope = rememberCoroutineScope()
        var directory by remember { mutableStateOf("") }
        var files by remember { mutableStateOf(emptyList<ProjectFileRow>()) }
        var status by remember { mutableStateOf("") }
        var diff by remember { mutableStateOf("") }
        var snapshot by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        var preview by remember { mutableStateOf<File?>(null) }
        var sessionFiles by remember { mutableStateOf(false) }
        var chooseCopy by remember { mutableStateOf(false) }
        var subject by remember { mutableStateOf<String?>(null) }
        var details by remember { mutableStateOf("") }
        var branches by remember { mutableStateOf("") }
        var login by remember { mutableStateOf(false) }
        var account by remember { mutableStateOf<String?>(null) }
        if (login) GitHubLoginHost(project.id, onDismiss = { login = false }) {
            login = false
            revision++
        }
        LaunchedEffect(revision) {
            try {
                account = withContext(Dispatchers.IO) {
                    val id = ProjectGitAccounts.currentId(context, project.id)
                    ProjectGitAccounts.available(context).firstOrNull { it.id == id }?.label
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "无法读取 GitHub 账号" }
        }
        preview?.let { ProjectFilePreview(it) { preview = null } }
        if (chooseCopy) ProjectWorkingCopiesDialog(context, project, onOpen = { path ->
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val copy = ProjectWorkspaceRepository.copies(context, project.id).single { it.relativePath == path }
                        ProjectWorkspaceRepository.selectLegacyCopy(context, project.id, copy.runId)
                    }
                    revision++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: "副本选择失败" }
                finally { chooseCopy = false }
            }
        }, onDismiss = onBack)
        LaunchedEffect(directory, revision) {
            try {
                files = emptyList()
                chooseCopy = withContext(Dispatchers.IO) { ProjectWorkspaceRepository.needsLegacyCopySelection(context, project.id) }
                if (chooseCopy) return@LaunchedEffect
                files = withContext(Dispatchers.IO) {
                    val workspace = checkNotNull(ProjectRepository.workspaceForConversation(context, conversationId))
                    check(workspace.binding.projectId == project.id) { "项目关联已变更" }
                    workspace.entriesWithSize(directory).map { (path, folder, size) ->
                        ProjectFileRow(path, folder, size)
                    }
                }
                error = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.localizedMessage ?: "读取项目失败" }
        }
        LaunchedEffect(revision) {
            status = ""
            diff = ""
            snapshot = null
            try {
                val git = checkNotNull(ProjectRepository.gitForConversation(context, conversationId, project.id))
                val result = git.viewStatus()
                status = result.first
                snapshot = result.second
                val tracked = git.perform("diff")
                diff = withContext(Dispatchers.IO) {
                    val workspace = checkNotNull(ProjectRepository.workspaceForConversation(context, conversationId))
                    check(workspace.binding.projectId == project.id) { "项目关联已变更" }
                    projectPreviewPatch(result.first, tracked) { workspace.projectFile(it) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { status = failure.localizedMessage ?: "Git 不可用，请检查终端权限与 Ubuntu" }
        }
        if (sessionFiles) {
            ConversationInsightsScreen(conversationId, "", onBack = { sessionFiles = false }, onArtifactClick = onArtifactClick, initialTab = 2)
        } else {
            ProjectWorkbenchPanel(project.name, directory, files, status, diff, snapshot, details, subject, error, busy, onBack,
                onDirectoryUp = { directory = directory.substringBeforeLast('/', "") },
                onFile = { row ->
                    if (row.directory) directory = row.path else scope.launch {
                        try {
                            preview = withContext(Dispatchers.IO) {
                                val workspace = checkNotNull(ProjectRepository.workspaceForConversation(context, conversationId))
                                check(workspace.binding.projectId == project.id) { "项目关联已变更" }
                                workspace.projectFile(row.path).also { check(it.isFile) }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.localizedMessage ?: "无法打开文件" }
                    }
                }, onSessionFiles = { sessionFiles = true }, onGitAction = { action, value, body ->
                    if (action == "refresh") revision++ else if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val git = checkNotNull(ProjectRepository.gitForConversation(context, conversationId, project.id))
                                error = null
                                details = ""
                                when (action) {
                                    "generate" -> { subject = null; subject = git.commitSubject(context, modelId) }
                                    "branches" -> branches = git.perform(action)
                                    else -> { details = git.perform(action, value, body); revision++ }
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.localizedMessage ?: "Git 操作失败" }
                            finally { busy = false }
                        }
                    }
                }, branches = branches, account = account, onAccount = { login = true },
                terminal = { ProjectTerminalHost(conversationId, project.id, directory) })
        }
    }
}
