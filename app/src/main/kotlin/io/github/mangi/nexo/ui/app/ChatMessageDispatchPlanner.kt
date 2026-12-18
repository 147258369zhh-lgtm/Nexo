package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.UserMessageUi

/** Pure construction of the chat data submitted to a newly allocated run. */
internal object ChatMessageDispatchPlanner {
    data class Plan(
        val runtimePrompt: String,
        val fileReferences: List<AgentFileReference>,
        val userMessage: UserMessageUi,
        val history: List<ConversationMessage>,
        val messages: List<io.github.mangi.nexo.ui.model.AgentChatMessageUi>,
        val userHistoryMessage: ConversationMessage,
        val nextState: AgentChatHomeUiState,
        val selectedSkillIds: List<String>,
        val previousOptimizedPrompt: String?,
    )

    fun plan(
        state: AgentChatHomeUiState,
        prompt: String,
        pendingImages: List<PendingImageUi>,
        pendingFileReferences: List<PendingFileReferenceUi>,
        editBoundary: AgentConversationRevisionReducer.Boundary?,
        preserveCurrentDraft: Boolean,
        selectedSkillIds: List<String>,
        runId: String,
        messageId: String?,
    ): Plan {
        val fileReferences = pendingFileReferences.map { it.reference }
        val runtimePrompt = AgentFileReferencePromptCodec.format(prompt, fileReferences)
        val reusablePrompt = editBoundary?.userMessage?.takeIf { it.content == runtimePrompt }
        val userMessage = UserMessageUi(
            id = editBoundary?.userMessage?.id ?: messageId ?: "user-$runId",
            content = runtimePrompt,
            images = pendingImages.map { it.dataUrl },
            isEdited = editBoundary != null,
            promptOptimizationAttempted = reusablePrompt?.promptOptimizationAttempted == true,
        )
        val history = editBoundary?.historyPrefix ?: state.history
        val messages = if (editBoundary == null) {
            state.messages + userMessage
        } else {
            state.messages.take(editBoundary.userMessageIndex) + userMessage
        }
        val historyImages = pendingImages.map { image ->
            AgentToolProtocol.ModelImage(
                reference = image.uri,
                mimeType = image.mimeType,
                bytes = 0,
                source = image.uri,
            )
        }
        val durableImageRefs = pendingImages.mapNotNull { image ->
            listOf(image.dataUrl, image.uri).firstOrNull { candidate ->
                candidate.isNotBlank() && !candidate.startsWith("data:", ignoreCase = true)
            }
        }.distinct().take(8)
        val userHistoryMessage = AgentConversationCodec.durableUserMessage(
            text = runtimePrompt,
            images = historyImages,
        ).copy(
            messageId = userMessage.id,
            imageRefs = durableImageRefs,
        )
        val nextState = if (preserveCurrentDraft) {
            state.copy(
                history = history,
                journal = editBoundary?.journalPrefix ?: state.journal,
                messageEdit = null,
            )
        } else {
            state.copy(
                history = history,
                journal = editBoundary?.journalPrefix ?: state.journal,
                input = "",
                pendingImages = emptyList(),
                pendingFileReferences = emptyList(),
                messageEdit = null,
            )
        }
        return Plan(
            runtimePrompt = runtimePrompt,
            fileReferences = fileReferences,
            userMessage = userMessage,
            history = history,
            messages = messages,
            userHistoryMessage = userHistoryMessage,
            nextState = nextState,
            selectedSkillIds = selectedSkillIds,
            previousOptimizedPrompt = reusablePrompt?.promptOptimizedContent,
        )
    }
}
