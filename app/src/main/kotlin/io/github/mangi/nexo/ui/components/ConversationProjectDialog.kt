package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.fork.projects.ProjectEntity
import io.github.mangi.nexo.fork.projects.ProjectException
import io.github.mangi.nexo.fork.projects.ProjectDevelopment
import io.github.mangi.nexo.fork.projects.developmentProject
import io.github.mangi.nexo.fork.projects.prepareDevelopment
import io.github.zhh_lgtm.nexo.ui.chat.GithubCredentialChoices
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.ProjectSubjectOption
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.mangi.nexo.fork.projects.ProjectWorkspaceRepository
import io.github.mangi.nexo.ui.screens.projects.ProjectWorkingCopiesDialog
import io.github.mangi.nexo.agent.runtime.ProjectGitAccounts
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton

private data class ProjectBindingOptions(val needsCopy: Boolean, val credentials: List<CredentialVaultEntry>)

private data class ConversationProjectChoices(val subject: ProjectSubjectOption?, val projects: List<ProjectEntity>)

@Composable
internal fun ConversationProjectDialog(
    conversationId: String?,
    onDismiss: () -> Unit,
    onProjectCreated: suspend (String) -> Unit = {},
    onBound: (String) -> Unit = {},
    beforeDraftBinding: (suspend () -> Unit)? = null,
) {
    val context = LocalContext.current
    val loadFailed by rememberUpdatedState(stringResource(R.string.projects_details_load_failed))
    val bindingSaved by rememberUpdatedState(stringResource(R.string.project_binding_saved))
    val subjectChanged by rememberUpdatedState(stringResource(R.string.project_subject_changed))
    val scope = rememberCoroutineScope()
    val formState = rememberSaveableStateHolder()
    var error by remember(conversationId) { mutableStateOf<String?>(null) }
    var selected by remember(conversationId) { mutableStateOf<ProjectEntity?>(null) }
    var draft by remember(conversationId) { mutableStateOf<io.github.mangi.nexo.fork.projects.ProjectDraft?>(null) }
    var creating by remember(conversationId) { mutableStateOf(conversationId == null) }
    var selectedId by remember(conversationId) { mutableStateOf<String?>(null) }
    var prepared by remember(conversationId) { mutableStateOf(false) }
    var busy by remember(conversationId) { mutableStateOf(false) }
    var refreshKey by remember(conversationId) { mutableIntStateOf(0) }
    val choices by produceState<ConversationProjectChoices?>(null, conversationId, refreshKey) {
        value = null
        try {
            val subject = ProjectRepository.subjectOptions(context)
                .firstOrNull { it.type == ProjectSubjectType.CONVERSATION && it.id == conversationId }
                ?: if (beforeDraftBinding != null && conversationId != null) {
                    ProjectSubjectOption(ProjectSubjectType.CONVERSATION, conversationId, "新建会话", 0L, null, null)
                } else null
            val projects = ProjectRepository.projects(context).first().filter { it.archivedAt == null }
            value = ConversationProjectChoices(subject, projects)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = loadFailed
        }
    }
    val subject = choices?.subject
    fun projectFailure(failure: Exception): String {
        if (failure is ProjectException && failure.code in setOf("BINDING_CHANGED", "SUBJECT_NOT_FOUND")) return subjectChanged
        val prefix = when {
            !prepared -> "准备项目失败"
            conversationId == null -> "项目已就绪，新建会话失败，请重试"
            else -> "项目已就绪，关联失败，请重试"
        }
        return "$prefix：${failure.message ?: loadFailed}"
    }
    fun setDraft(value: () -> io.github.mangi.nexo.fork.projects.ProjectDraft) {
        try {
            error = null
            draft = value()
            selected = null
            prepared = false
        } catch (failure: Exception) {
            error = failure.message ?: loadFailed
        }
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) setDraft { ProjectDevelopment.directory(uri) }
    }
    if (!creating && selected == null) {
        io.github.zhh_lgtm.nexo.ui.chat.ConversationProjectChoices(
            title = if (subject?.projectId == null) "关联或新建项目" else "更换项目",
            subjectTitle = subject?.title,
            busy = busy,
            loading = choices == null,
            error = error,
            emptyMessage = stringResource(if (subject == null) R.string.project_subject_unavailable else R.string.project_no_active_projects),
            projects = (if (subject != null) choices?.projects.orEmpty() else emptyList()).map { project ->
                io.github.zhh_lgtm.nexo.ui.chat.ConversationProjectChoice(
                    project.id, project.name, project.rootDisplayName,
                    if (project.providerId == "github") "GITHUB" else project.source,
                )
            },
            selectedId = selectedId,
            onCreate = { creating = true; error = null },
            onSelect = { selectedId = it; prepared = false },
            onConfirm = {
                val target = choices?.projects?.firstOrNull { it.id == selectedId }
                if (target?.id == subject?.projectId) onDismiss()
                else if (target != null && subject != null) {
                    busy = true
                    scope.launch {
                        try {
                            val needsOptions = withContext(Dispatchers.IO) {
                                ProjectWorkspaceRepository.needsLegacyCopySelection(context, target.id) ||
                                    target.providerId == "github"
                            }
                            if (subject.projectId != null || needsOptions) {
                                selected = target
                            } else {
                                beforeDraftBinding?.invoke()
                                ProjectRepository.prepareDevelopment(context, target)
                                prepared = true
                                ProjectRepository.bindSubjectIfUnchanged(context, target.id, subject)
                                onBound(target.id)
                                NexoNotice.show(context, bindingSaved, NexoNotice.SHORT)
                                onDismiss()
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = projectFailure(failure)
                        } finally { busy = false }
                    }
                }
            },
            onRetry = { error = null; prepared = false; refreshKey++ },
            onDismiss = { if (!busy) onDismiss() },
        )
    } else if (creating && draft == null && selected == null) {
        io.github.zhh_lgtm.nexo.ui.chat.ConversationProjectDialog(show = true, title = "新建或导入项目", onDismiss = { if (!busy) onDismiss() }) {
            androidx.compose.foundation.layout.Column {
                subject?.let { top.yukonga.miuix.kmp.basic.Text("创建后将关联到「${it.title}」。") }
                formState.SaveableStateProvider("project-form") {
                    io.github.zhh_lgtm.nexo.ui.chat.DevelopmentProjectForm(busy, { directory.launch(null) }) { github, input ->
                        setDraft { if (github) ProjectDevelopment.github(input) else ProjectDevelopment.local(input) }
                    }
                }
                error?.let { top.yukonga.miuix.kmp.basic.Text(it, color = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.error) }
                if (conversationId != null) TextButton(text = "返回", onClick = { creating = false; error = null })
            }
        }
    } else {
        val target = selected
        val currentDraft = draft
        var optionsRefresh by remember(currentDraft?.rootIdentityKey ?: target?.id) { mutableIntStateOf(0) }
        var selectedCredential by remember(currentDraft?.rootIdentityKey ?: target?.id) { mutableStateOf<String?>(null) }
        var chooseCopy by remember(currentDraft?.rootIdentityKey ?: target?.id) { mutableStateOf(false) }
        var login by remember { mutableStateOf(false) }
        if (login) GitHubLoginHost(null, onDismiss = { login = false }) { entry ->
            selectedCredential = entry.id
            optionsRefresh++
            login = false
        }
        val options by produceState<ProjectBindingOptions?>(null, target?.id, currentDraft?.rootIdentityKey, optionsRefresh) {
            value = null
            try {
                value = withContext(Dispatchers.IO) {
                    ProjectBindingOptions(
                        target?.let { ProjectWorkspaceRepository.needsLegacyCopySelection(context, it.id) } ?: false,
                        if ((target?.providerId ?: currentDraft?.providerId) == "github") ProjectGitAccounts.available(context) else emptyList(),
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: loadFailed }
        }
        if (chooseCopy && target != null) ProjectWorkingCopiesDialog(context, target, onOpen = { path ->
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val copy = ProjectWorkspaceRepository.copies(context, target.id).single { it.relativePath == path }
                        ProjectWorkspaceRepository.selectLegacyCopy(context, target.id, copy.runId)
                    }
                    error = null
                    optionsRefresh++
                    chooseCopy = false
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: loadFailed; chooseCopy = false }
                finally { busy = false }
            }
        }, onDismiss = { if (!busy) chooseCopy = false })
        val projectName = target?.name ?: checkNotNull(currentDraft).name
        io.github.zhh_lgtm.nexo.ui.chat.ConversationProjectConfirmation(
            show = !chooseCopy,
            title = when {
                conversationId == null -> "创建项目"
                subject?.projectId != null -> "更换项目"
                creating -> "创建并关联项目"
                else -> "关联项目"
            },
            message = subject?.projectName?.let { stringResource(R.string.project_move_confirmation, it, projectName) }
                ?: when {
                    conversationId == null -> "创建「$projectName」并开始新会话？"
                    creating -> "创建「$projectName」并关联到当前会话？"
                    else -> stringResource(R.string.project_bind_confirmation, projectName)
                },
            isSaf = (target?.source ?: currentDraft?.source) == "SAF",
            needsCopy = options?.needsCopy == true,
            busy = busy,
            error = error,
            confirmEnabled = !busy && (subject != null || conversationId == null) && options != null && options?.needsCopy == false,
            onChooseCopy = { chooseCopy = true },
            onCancel = { if (!busy) { selected = null; draft = null; prepared = false; error = null; refreshKey++ } },
            onConfirm = {
                        val option = subject
                        busy = true
                        scope.launch {
                            try {
                                beforeDraftBinding?.invoke()
                                if (target == null && currentDraft?.source == "SAF") {
                                    context.contentResolver.takePersistableUriPermission(android.net.Uri.parse(currentDraft.rootIdentityKey),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                                }
                                val project = target ?: ProjectRepository.developmentProject(context, checkNotNull(currentDraft)).also { selected = it }
                                if (!prepared) {
                                    selectedCredential?.let { ProjectRepository.bindGithubAccount(context, project.id, it) }
                                    ProjectRepository.prepareDevelopment(context, project)
                                    prepared = true
                                }
                                if (option != null) {
                                    ProjectRepository.bindSubjectIfUnchanged(context, project.id, option)
                                    onBound(project.id)
                                    NexoNotice.show(context, bindingSaved, NexoNotice.SHORT)
                                } else {
                                    onProjectCreated(project.id)
                                }
                                onDismiss()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                error = projectFailure(failure)
                            }
                            finally { busy = false }
                        }
                    },
            confirmLabel = if (creating) { if (conversationId == null) "创建并开始会话" else "创建并关联" } else "关联到此会话",
            extra = {
                if ((target?.providerId ?: currentDraft?.providerId) == "github" && options != null) {
                    GithubCredentialChoices(options!!.credentials.map { it.id to it.label }, selectedCredential, busy) { selectedCredential = it }
                    TextButton(text = "登录 / 绑定 GitHub 账号", onClick = { if (!busy) login = true })
                }
                if (options == null && error != null) TextButton(text = stringResource(R.string.action_retry), onClick = { error = null; optionsRefresh++ })
            },
        )
    }
}
