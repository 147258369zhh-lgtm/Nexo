package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.ReportNexoMotionBlock
import top.yukonga.miuix.kmp.nav.core.LocalNavTransitionScope

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.fork.conversations.ConversationPaneOrganizationStore
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.ui.components.ConversationFolderDialogRequest
import io.github.mangi.nexo.ui.components.LocalPaneQuickJump
import io.github.mangi.nexo.ui.components.PaneQuickJumpActions
import io.github.mangi.nexo.ui.components.RoleplayChatUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Composable
internal fun AgentRootRoutedShell(
    route: AppRoute,
    controller: AgentRootController,
    agentState: AgentAppState,
    activeMeetingRoom: MeetingRoomEntity?,
    chatCharacter: RoleplayChatUi?,
    exportLaunchers: AgentRootExportLaunchers,
    uiScope: CoroutineScope,
    homeGesturesEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    ReportNexoMotionBlock(LocalNavTransitionScope.current?.isRunning == true)
    val context = LocalContext.current
    val resources = LocalResources.current
    val characterId = if (route is AppRoute.Home && controller.activeMeetingRoomId == null && chatCharacter != null) {
        agentState.homeState.roleplay?.characterId
    } else null
    val conversationId = if (characterId != null) agentState.conversationPaneState.selectedConversationId else null
    val paneQuickJump = remember(controller) {
        PaneQuickJumpActions(
            onNavigateRoute = controller::navigateFromQuickJumpOrControl,
        )
    }
    CompositionLocalProvider(LocalPaneQuickJump provides paneQuickJump) {
        AgentAppShell(
            currentRoute = route,
            isCurrentRoute = controller.backStack.lastOrNull() == route && homeGesturesEnabled,
            conversationPaneState = if (route is AppRoute.Home) agentState.conversationPaneState else null,
            isConversationPaneOpen = controller.conversationPaneOpen,
            onBack = controller::popRoute,
            onOpenConversationPane = { controller.conversationPaneOpen = true },
            onDismissConversationPane = { controller.conversationPaneOpen = false },
            onSearchConversations = { query -> agentState.updateSearchQuery(query) },
            onCreateProjectConversation = { projectId ->
                uiScope.launch {
                    try {
                        val id = agentState.createProjectConversation(context.applicationContext, projectId)
                        controller.selectConversation(id)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) { NexoNotice.show(context, "新建项目会话失败：" + (failure.message ?: "请重试")) }
                }
            },
            onConversationPaneModeChange = { showMeetings, meetingRoomId ->
                controller.selectHomeMode(showMeetings, meetingRoomId, closePane = false)
            },
            onOpenTerminal = { controller.pushRoute(AppRoute.Terminal) },
            onOpenBranches = {
                controller.pushRoute(
                    AppRoute.ConversationBranches(agentState.conversationPaneState.selectedConversationId),
                )
            },
            onOpenBrowser = controller::openConversationBrowser,
            onSelectConversation = controller::selectConversation,
            onConversationTogglePin = { conversation ->
                agentState.toggleConversationPin(conversation.id)
            },
            onConversationRename = { conversation ->
                controller.conversationRenameTarget = conversation
            },
            onConversationExport = exportLaunchers.launchConversationExport,
            onConversationDelete = { conversation ->
                controller.conversationDeleteTarget = conversation
            },
            onConversationSwipeDelete = { id ->
                if (agentState.conversationPaneState.unfilteredConversations.any { it.id == id }) {
                    controller.deleteConversation(id, agentState::deleteConversation)
                }
            },
            onConversationArchive = { conversation ->
                agentState.archiveConversation(conversation.id)
                if (conversation.id == agentState.conversationPaneState.selectedConversationId) {
                    agentState.setConversationArchiveViewOpen(true)
                }
            },
            onConversationRestore = { conversation ->
                agentState.restoreConversation(conversation.id)
            },
            onConversationMoveToFolder = { conversation ->
                controller.folderDialogRequest = ConversationFolderDialogRequest.MoveConversation(conversation)
            },
            onConversationDropToFolder = { conversationId, folderId ->
                uiScope.launch { agentState.moveConversationToFolder(conversationId, folderId) }
            },
            onPanePlacement = { placement ->
                uiScope.launch {
                    controller.panePlacementMutex.withLock {
                        runCatching {
                            if (placement.subject.kind == ConversationSubject.Kind.MEETING) {
                                ConversationPaneOrganizationStore.validateMeetingFolder(context, placement.folderId)
                            } else {
                                check(
                                    placement.folderId == null ||
                                        agentState.conversationPaneState.folders.any { it.id == placement.folderId },
                                ) {
                                    "文件夹已不存在，请重试"
                                }
                            }
                            when (placement.subject.kind) {
                                ConversationSubject.Kind.CHAT -> {
                                    val row = agentState.conversationPaneState.unfilteredConversations
                                        .firstOrNull { it.id == placement.subject.id }
                                        ?: error("会话已不存在")
                                    // UI snapshots can lag behind the preceding placement command.
                                    // Pinning preserves the latest folder, including queued moves.
                                    if (!placement.pinned) {
                                        agentState.moveConversationToFolder(row.id, placement.folderId)
                                    }
                                    check(agentState.setConversationPinned(row.id, placement.pinned)?.await() != false) {
                                        "置顶状态保存失败"
                                    }
                                }
                                ConversationSubject.Kind.MEETING -> withContext(Dispatchers.IO) {
                                    MeetingRepository.setRoomPinned(context, placement.subject.id, placement.pinned)
                                }
                                else -> error("无法移动此条目")
                            }
                            ConversationPaneOrganizationStore.savePlacement(context, placement)
                        }.onFailure { error ->
                            NexoNotice.show(
                                context,
                                "移动未完成：${error.message ?: "请重试"}",
                                NexoNotice.LONG,
                            )
                        }
                    }
                }
            },
            onOpenMeetingRoom = controller::openMeetingRoom,
            onMeetingRoomRename = { room -> controller.meetingRoomRenameTarget = room },
            onMeetingRoomTogglePin = { room ->
                uiScope.launch {
                    runCatching {
                        MeetingRepository.setRoomPinned(
                            context.applicationContext,
                            room.id,
                            room.pinnedAt == null,
                        )
                    }.onFailure { error ->
                        NexoNotice.show(
                            context,
                            "置顶操作失败：${error.message ?: error.javaClass.simpleName}",
                            NexoNotice.LONG,
                        )
                    }
                }
            },
            onMeetingRoomExport = exportLaunchers.launchMeetingRoomExport,
            onMeetingRoomDelete = { room -> controller.meetingRoomDeleteTarget = room },
            onMeetingRoomArchiveChange = { room, archived ->
                uiScope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            MeetingRepository.setRoomArchived(
                                context = context.applicationContext,
                                roomId = room.id,
                                archived = archived,
                            )
                        }
                    }.onSuccess {
                        controller.meetingArchiveViewOpen = archived
                        controller.conversationPaneShowsMeetings = true
                        if (archived && controller.activeMeetingRoomId == room.id) {
                            controller.activeMeetingRoomId = null
                        }
                    }.onFailure { error ->
                        NexoNotice.show(
                            context,
                            "${if (archived) "归档" else "恢复"}失败：" +
                                (error.message ?: error.javaClass.simpleName),
                            NexoNotice.LONG,
                        )
                    }
                }
            },
            onCreateFolder = { controller.folderDialogRequest = ConversationFolderDialogRequest.Create(null) },
            onRenameFolder = { folder -> controller.folderDialogRequest = ConversationFolderDialogRequest.Menu(folder) },
            onArchiveViewChange = agentState::setConversationArchiveViewOpen,
            onOpenTools = { controller.pushRoute(AppRoute.Tools) },
            onOpenSkills = { controller.pushRoute(AppRoute.CapabilityCenter) },
            onOpenCharacters = { controller.pushRoute(AppRoute.Characters) },
            onOpenPermissions = { controller.pushRoute(AppRoute.Permissions) },
            onOpenSettings = { controller.pushRoute(AppRoute.Settings) },
            onOpenModelProviders = { controller.pushRoute(AppRoute.ModelProviders) },
            homeTitle = if (route is AppRoute.Home && controller.activeMeetingRoomId != null) {
                activeMeetingRoom?.title?.takeIf(String::isNotBlank)
                    ?: resources.getString(R.string.meeting_room_title)
            } else {
                null
            },
            showMeetingsByDefault = controller.conversationPaneShowsMeetings,
            activeMeetingRoomId = controller.activeMeetingRoomId,
            meetingArchiveViewOpen = controller.meetingArchiveViewOpen,
            onMeetingArchiveViewChange = { controller.meetingArchiveViewOpen = it },
            homeCharacter = if (route is AppRoute.Home && controller.activeMeetingRoomId == null) {
                chatCharacter
            } else {
                null
            },
            onOpenCharacter = {
                agentState.homeState.roleplay?.let { controller.pushRoute(AppRoute.CharacterDetail(it.characterId)) }
            },
            onDetachCharacter = if (conversationId != null && characterId != null) {
                { agentState.detachCharacter(conversationId, characterId) }
            } else null,
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                content()
            }
        }
    }
}
