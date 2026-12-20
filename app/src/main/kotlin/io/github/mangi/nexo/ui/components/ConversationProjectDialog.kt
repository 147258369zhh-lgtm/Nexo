package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.fork.projects.ProjectEntity
import io.github.mangi.nexo.fork.projects.ProjectDevelopment
import io.github.mangi.nexo.fork.projects.developmentProject
import io.github.mangi.nexo.fork.projects.prepareDevelopment
import io.github.zhh_lgtm.nexo.ui.chat.DevelopmentProjectForm
import io.github.zhh_lgtm.nexo.ui.chat.GithubCredentialChoices
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.ProjectSubjectOption
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.mangi.nexo.fork.projects.ProjectWorkspaceRepository
import io.github.mangi.nexo.ui.screens.projects.ProjectWorkingCopiesDialog
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

private data class ProjectBindingOptions(val needsCopy: Boolean, val credentials: List<CredentialVaultEntry>)

private data class ConversationProjectChoices(val subject: ProjectSubjectOption?, val projects: List<ProjectEntity>)

@Composable
internal fun ConversationProjectDialog(conversationId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val loadFailed by rememberUpdatedState(stringResource(R.string.projects_details_load_failed))
    val bindingSaved by rememberUpdatedState(stringResource(R.string.project_binding_saved))
    val subjectChanged by rememberUpdatedState(stringResource(R.string.project_subject_changed))
    val scope = rememberCoroutineScope()
    var error by remember(conversationId) { mutableStateOf<String?>(null) }
    var selected by remember(conversationId) { mutableStateOf<ProjectEntity?>(null) }
    var busy by remember(conversationId) { mutableStateOf(false) }
    var refreshKey by remember(conversationId) { mutableIntStateOf(0) }
    val choices by produceState<ConversationProjectChoices?>(null, conversationId, refreshKey) {
        value = null
        try {
            val subject = ProjectRepository.subjectOptions(context)
                .firstOrNull { it.type == ProjectSubjectType.CONVERSATION && it.id == conversationId }
            val projects = ProjectRepository.projects(context).first().filter { it.archivedAt == null }
            value = ConversationProjectChoices(subject, projects)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = loadFailed
        }
    }
    val subject = choices?.subject
    fun prepare(draft: () -> io.github.mangi.nexo.fork.projects.ProjectDraft) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                error = null
                selected = ProjectRepository.developmentProject(context, draft())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: loadFailed }
            finally { busy = false }
        }
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) prepare {
            context.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            ProjectDevelopment.directory(uri)
        }
    }
    if (selected == null) {
        WindowDialog(show = true, title = stringResource(R.string.project_add_conversation), onDismissRequest = onDismiss) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (subject != null) DevelopmentProjectForm(busy, { directory.launch(null) }) { github, input ->
                    prepare { if (github) ProjectDevelopment.github(input) else ProjectDevelopment.local(input) }
                }
                when {
                    error != null -> {
                        Text(error.orEmpty(), color = MiuixTheme.colorScheme.error)
                        TextButton(text = stringResource(R.string.action_retry), onClick = { error = null; refreshKey++ })
                    }
                    choices == null -> Text(stringResource(R.string.projects_loading))
                    subject == null -> Text(stringResource(R.string.project_subject_unavailable))
                    choices!!.projects.isEmpty() -> Text(stringResource(R.string.project_no_active_projects))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                        items(choices!!.projects, key = { it.id }) { project ->
                            ArrowPreference(title = project.name,
                                summary = if (project.id == subject.projectId) stringResource(R.string.project_current) else project.rootDisplayName,
                                onClick = { if (!busy && project.id != subject.projectId) selected = project })
                        }
                    }
                }
                TextButton(text = stringResource(R.string.action_cancel), onClick = onDismiss)
            }
        }
    } else {
        val target = selected ?: return
        var optionsRefresh by remember(target.id) { mutableIntStateOf(0) }
        var selectedCredential by remember(target.id) { mutableStateOf<String?>(null) }
        var chooseCopy by remember(target.id) { mutableStateOf(false) }
        val options by produceState<ProjectBindingOptions?>(null, target.id, optionsRefresh) {
            value = null
            try {
                value = withContext(Dispatchers.IO) {
                    ProjectBindingOptions(
                        ProjectWorkspaceRepository.needsLegacyCopySelection(context, target.id),
                        if (target.providerId == "github") CredentialVaultRepository(context).listAll()
                            .filter { it.host == "github.com" } else emptyList(),
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: loadFailed }
        }
        if (chooseCopy) ProjectWorkingCopiesDialog(context, target, onOpen = { path ->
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
        WindowDialog(show = !chooseCopy, title = stringResource(R.string.project_add_conversation), onDismissRequest = { if (!busy) { selected = null; error = null; refreshKey++ } }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val projectName = subject?.projectName
                Text(if (projectName != null) stringResource(R.string.project_move_confirmation, projectName, target.name)
                    else stringResource(R.string.project_bind_confirmation, target.name))
                if (target.source == "SAF") Text("共享本地工作副本，原目录只在确认发布后写入。")
                if (options?.needsCopy == true) {
                    Text("该项目有多个旧工作副本，请选择共享副本。")
                    TextButton(text = "选择工作副本", onClick = { if (!busy) chooseCopy = true })
                }
                if (target.providerId == "github" && options != null) {
                    GithubCredentialChoices(
                        credentials = options!!.credentials.map { it.id to it.label },
                        selectedId = selectedCredential,
                        busy = busy,
                        onSelect = { selectedCredential = it },
                    )
                }
                if (options == null && error != null) TextButton(text = stringResource(R.string.action_retry), onClick = { error = null; optionsRefresh++ })
                if (busy) Text("准备项目中…")
                error?.let { Text(it, color = MiuixTheme.colorScheme.error) }
                MiuixDialogActions(confirmText = stringResource(R.string.projects_bind), confirmEnabled = !busy && subject != null && options != null && options?.needsCopy == false,
                    onCancel = { if (!busy) { selected = null; error = null; refreshKey++ } }, onConfirm = {
                        val option = subject ?: return@MiuixDialogActions
                        busy = true
                        scope.launch {
                            try {
                                selectedCredential?.let { ProjectRepository.bindGithubAccount(context, target.id, it) }
                                ProjectRepository.prepareDevelopment(context, target)
                                ProjectRepository.bindSubjectIfUnchanged(context, target.id, option)
                                NexoNotice.show(context, bindingSaved, NexoNotice.SHORT)
                                onDismiss()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                error = if (failure is io.github.mangi.nexo.fork.projects.ProjectException) subjectChanged
                                    else failure.message ?: loadFailed
                            }
                            finally { busy = false }
                        }
                    })
            }
        }
    }
}
