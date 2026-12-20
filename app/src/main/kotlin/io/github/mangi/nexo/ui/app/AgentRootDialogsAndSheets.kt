package io.github.mangi.nexo.ui.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.components.ConversationFolderDialogs
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomCreateDialog
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomDeleteDialog
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomRenameDialog
import kotlinx.coroutines.CoroutineScope
import top.yukonga.miuix.kmp.layout.DialogDefaults

@Composable
internal fun AgentRootDialogsAndSheets(
    controller: AgentRootController,
    agentState: AgentAppState,
    characterStore: CharacterLibraryStore,
    uiScope: CoroutineScope,
) {
    val context = LocalContext.current

    if (controller.createMeetingRoomDialogOpen) {
        MeetingRoomCreateDialog(
            onDismiss = controller::dismissCreateMeetingRoomDialog,
            onCreated = controller::onMeetingRoomCreated,
        )
    }

    WindowDialog(
        show = agentState.isCreatingConversationBranch,
        title = stringResource(R.string.branch_create),
        summary = stringResource(agentState.conversationBranchPhase),
        onDismissRequest = agentState::cancelConversationBranch,
    ) {
        TextButton(
            text = stringResource(R.string.action_cancel),
            onClick = agentState::cancelConversationBranch,
            enabled = agentState.canCancelConversationBranch,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    controller.contextBudgetConversationId?.let { conversationId ->
        val historySize by remember(agentState) {
            derivedStateOf { agentState.homeState.history.size }
        }
        ConversationContextBudgetDialog(
            conversationId = conversationId,
            historySize = historySize,
            onCompactSelection = { selection -> agentState.compactCurrentContext(selection) },
            onCompactSelections = { selections -> agentState.compactCurrentContext(selections = selections) },
            onDismiss = { controller.contextBudgetConversationId = null },
        )
    }

    controller.meetingRoomRenameTarget?.let { room ->
        MeetingRoomRenameDialog(
            roomId = room.id,
            currentTitle = room.title,
            onDismiss = { controller.meetingRoomRenameTarget = null },
        )
    }

    controller.meetingRoomDeleteTarget?.let { room ->
        MeetingRoomDeleteDialog(
            roomId = room.id,
            roomTitle = room.title,
            onDismiss = { controller.meetingRoomDeleteTarget = null },
            onDeleted = {
                controller.meetingRoomDeleteTarget = null
                if (controller.activeMeetingRoomId == room.id) {
                    controller.exitMeetingToChat()
                }
            },
        )
    }

    characterStore.notice?.let { notice ->
        WindowDialog(
            show = true,
            title = "角色",
            summary = notice,
            cornerRadius = DialogDefaults.CornerRadius,
            onDismissRequest = characterStore::dismissNotice,
        ) {
            top.yukonga.miuix.kmp.basic.TextButton(
                text = "知道了",
                onClick = characterStore::dismissNotice,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    controller.conversationRenameTarget?.let { conversation ->
        var renameInput by remember(conversation.id) { mutableStateOf(conversation.title) }
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_rename_title),
            onDismissRequest = { controller.conversationRenameTarget = null },
        ) {
            Column {
                TextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = stringResource(R.string.conversation_rename_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MiuixDialogActions(
                    confirmText = stringResource(R.string.action_save),
                    confirmEnabled = renameInput.isNotBlank(),
                    onCancel = { controller.conversationRenameTarget = null },
                    onConfirm = {
                        agentState.renameConversation(conversation.id, renameInput)
                        controller.conversationRenameTarget = null
                    },
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }

    ConversationFolderDialogs(
        request = controller.folderDialogRequest,
        folders = agentState.conversationPaneState.folders,
        onRequestChange = { controller.folderDialogRequest = it },
        onCreate = { name, parentId ->
            agentState.createConversationFolder(name, parentId)
        },
        onRename = agentState::renameConversationFolder,
        onMoveFolder = agentState::moveConversationFolder,
        onMoveConversation = agentState::moveConversationToFolder,
        onSetFolderPinned = agentState::setConversationFolderPinned,
        onDelete = agentState::deleteConversationFolder,
    )

    controller.conversationDeleteTarget?.let { conversation ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_delete_title),
            summary = stringResource(
                if (conversation.isActiveRun) R.string.conversation_stop_and_delete_message
                else R.string.conversation_delete_message,
            ),
            onDismissRequest = { controller.conversationDeleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(
                    if (conversation.isActiveRun) R.string.conversation_stop_and_delete
                    else R.string.action_delete,
                ),
                destructive = true,
                onCancel = { controller.conversationDeleteTarget = null },
                onConfirm = {
                    controller.deleteConversation(conversation.id, agentState::deleteConversation)
                    controller.conversationDeleteTarget = null
                },
            )
        }
    }

    controller.messageDeleteTarget?.let { target ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_delete_message_title),
            summary = if (target.laterTurnCount == 0) {
                stringResource(R.string.conversation_delete_message_body)
            } else {
                pluralStringResource(
                    R.plurals.conversation_delete_later_turns,
                    target.laterTurnCount,
                    target.laterTurnCount,
                )
            },
            onDismissRequest = { controller.messageDeleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { controller.messageDeleteTarget = null },
                onConfirm = {
                    agentState.deleteMessageTurn(target.messageId)
                    controller.messageDeleteTarget = null
                },
            )
        }
    }

    controller.messageRegenerateTarget?.let { target ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_regenerate_title),
            summary = if (target.laterTurnCount == 0) {
                stringResource(R.string.conversation_regenerate_current_turn)
            } else {
                pluralStringResource(
                    R.plurals.conversation_regenerate_later_turns,
                    target.laterTurnCount,
                    target.laterTurnCount,
                )
            },
            onDismissRequest = { controller.messageRegenerateTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_regenerate),
                destructive = true,
                onCancel = { controller.messageRegenerateTarget = null },
                onConfirm = {
                    agentState.regenerateMessage(target.messageId)
                    controller.messageRegenerateTarget = null
                },
            )
        }
    }
}
