package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.fork.projects.ProjectEntity
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.mangi.nexo.ui.components.ConversationProjectDialog
import io.github.mangi.nexo.ui.components.SubjectArtifactPreview
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@Composable
internal fun rememberProjectLauncher(state: AgentAppState, controller: AgentRootController): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val selected = state.conversationPaneState.selectedConversationId
    var picking by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(selected) { if (picking != selected) picking = null }
    if (selected != null && picking == selected) {
        ConversationProjectDialog(selected, onDismiss = { picking = null },
            beforeDraftBinding = if (selected in state.sessionBranchStore.publishedConversations) null
                else suspend { state.sessionBranchStore.persistForProject(selected) },
            onBound = { projectId ->
            controller.pushRoute(AppRoute.ProjectWorkbench(selected, projectId))
        })
    }
    return open@{
        if (loading) return@open
        loading = true
        scope.launch {
            try {
                if (selected == null) controller.createConversation()
                val id = checkNotNull(state.sessionBranchStore.selectedConversationId)
                val binding = ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, id)
                if (state.sessionBranchStore.selectedConversationId != id) return@launch
                if (binding != null) controller.pushRoute(AppRoute.ProjectWorkbench(id, binding.projectId))
                else {
                    if (state.sessionBranchStore.selectedConversationId == id) picking = id
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                NexoNotice.show(context, failure.message ?: "无法打开项目", NexoNotice.SHORT)
            } finally { loading = false }
        }
    }
}

@Composable
internal fun ProjectWorkbenchDestination(route: AppRoute.ProjectWorkbench, modelId: String?, back: () -> Unit) {
    val context = LocalContext.current
    var project by remember(route) { mutableStateOf<ProjectEntity?>(null) }
    var artifact by remember(route) { mutableStateOf<String?>(null) }
    LaunchedEffect(route) {
        try {
            combine(ProjectRepository.project(context, route.projectId), ProjectRepository.conversationBindings(context)) { item, links ->
                item?.takeIf { it.archivedAt == null && links.any { link ->
                    link.subjectId == route.conversationId && link.projectId == route.projectId
                } }
            }.collect { item ->
                project = checkNotNull(item) { "项目关联已变更" }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            NexoNotice.show(context, failure.message ?: "项目不可用", NexoNotice.SHORT)
            back()
        }
    }
    project?.let { ProjectWorkbenchHost(route.conversationId, it, modelId, back) { id -> artifact = id } }
    artifact?.let { SubjectArtifactPreview(it) { artifact = null } }
}
