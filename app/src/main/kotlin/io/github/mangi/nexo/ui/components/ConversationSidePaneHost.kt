package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.NexoGlassBackdrop
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.application.approval.observePendingConversationIndex
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow

@Composable
internal fun ConversationSidePaneScaffold(
    state: ConversationPaneUiState,
    visible: Boolean,
    backHandlerEnabled: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    onSearchChange: (String) -> Unit,
    onCreateProjectConversation: suspend (String) -> Unit,
    onConversationSelected: (String) -> Unit,
    onConversationTogglePin: (ConversationSummaryUi) -> Unit,
    onConversationRename: (ConversationSummaryUi) -> Unit,
    onConversationExport: (ConversationSummaryUi) -> Unit,
    onConversationDelete: (ConversationSummaryUi) -> Unit,
    onConversationSwipeDelete: (String) -> Unit,
    onConversationArchive: (ConversationSummaryUi) -> Unit,
    onConversationRestore: (ConversationSummaryUi) -> Unit,
    onConversationMoveToFolder: (ConversationSummaryUi) -> Unit,
    onConversationDropToFolder: (conversationId: String, folderId: String) -> Unit = { _, _ -> },
    onPanePlacement: (io.github.mangi.nexo.fork.conversations.ConversationPanePlacement) -> Unit = {},
    onOpenMeetingRoom: (String) -> Unit,
    onMeetingRoomRename: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomTogglePin: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomExport: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomDelete: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomArchiveChange: (MeetingRoomSummaryRow, Boolean) -> Unit,
    onCreateFolder: () -> Unit,
    onRenameFolder: (ConversationFolderUi) -> Unit,
    onArchiveViewChange: (Boolean) -> Unit,
    onPaneModeChange: (showMeetings: Boolean, meetingRoomId: String?) -> Unit,
    meetingArchiveViewOpen: Boolean = false,
    onMeetingArchiveViewChange: (Boolean) -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenModelProviders: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenPermissions: () -> Unit,
    showMeetingsByDefault: Boolean = false,
    activeMeetingRoomId: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val glass = io.github.mangi.nexo.ui.app.LocalNexoDesignTokens.current.skin.isGlass
    val profile = io.github.mangi.nexo.ui.app.LocalNexoPresentationProfile.current
    ConversationDrawer(
        visible = visible,
        backHandlerEnabled = backHandlerEnabled,
        onOpen = onOpen,
        onDismiss = onDismiss,
        modifier = modifier,
        compactPane = profile.id in setOf("omni", "aurora"),
        containerColor = conversationPaneContainerColor(),
        glassDrawerEnabled = glass && rememberGlassRenderPolicy().sampleBackdrop,
        closeLabel = stringResource(R.string.action_close),
        glassSurface = { layer, surfaceModifier ->
            NexoGlassBackdrop(
                modifier = surfaceModifier, backdrop = layer, cornerRadius = 0.dp,
                refract = false, intensity = 1.06f, scaleCorner = false,
            )
        },
        panel = { drawerBackdrop, paneWidth, panelListState, isRevealed, panelModifier ->
            val context = LocalContext.current.applicationContext
            val pendingConversations by remember(context) { observePendingConversationIndex(context) }
                .collectAsStateWithLifecycle(initialValue = emptySet(), minActiveState = Lifecycle.State.RESUMED)
            CompositionLocalProvider(
                LocalNexoBackdrop provides drawerBackdrop,
                LocalPendingConversationIndex provides pendingConversations,
            ) {
                ConversationPanePanel(
                    state = state,
                    width = paneWidth,
                    listState = panelListState,
                    onSearchChange = onSearchChange,
                    onCreateProjectConversation = onCreateProjectConversation,
                    onConversationSelected = onConversationSelected,
                    onConversationTogglePin = onConversationTogglePin,
                    onConversationRename = onConversationRename,
                    onConversationExport = onConversationExport,
                    onConversationDelete = onConversationDelete,
                    onConversationSwipeDelete = onConversationSwipeDelete,
                    onConversationArchive = onConversationArchive,
                    onConversationRestore = onConversationRestore,
                    onConversationMoveToFolder = onConversationMoveToFolder,
                    onConversationDropToFolder = onConversationDropToFolder,
                    onPanePlacement = onPanePlacement,
                    onOpenMeetingRoom = onOpenMeetingRoom,
                    onMeetingRoomRename = onMeetingRoomRename,
                    onMeetingRoomTogglePin = onMeetingRoomTogglePin,
                    onMeetingRoomExport = onMeetingRoomExport,
                    onMeetingRoomDelete = onMeetingRoomDelete,
                    onMeetingRoomArchiveChange = onMeetingRoomArchiveChange,
                    onCreateFolder = onCreateFolder,
                    onRenameFolder = onRenameFolder,
                    onArchiveViewChange = onArchiveViewChange,
                    onPaneModeChange = onPaneModeChange,
                    meetingArchiveViewOpen = meetingArchiveViewOpen,
                    onMeetingArchiveViewChange = onMeetingArchiveViewChange,
                    onOpenSettings = onOpenSettings,
                    onOpenModelProviders = onOpenModelProviders,
                    onOpenTools = onOpenTools,
                    onOpenSkills = onOpenSkills,
                    onOpenCharacters = onOpenCharacters,
                    onOpenPermissions = onOpenPermissions,
                    showMeetingsByDefault = showMeetingsByDefault,
                    activeMeetingRoomId = activeMeetingRoomId,
                    activityAnimationEnabled = isRevealed,
                    active = true,
                    modifier = panelModifier,
                )
            }
        },
        content = content,
    )
}
