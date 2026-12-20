package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
import io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageDispatchPlannerTest {
    @Test
    fun normalSendAppendsMessageAndClearsInputAndAttachments() {
        val image = imageDraft()
        val file = fileDraft()
        val initial = state().copy(input = "look at this", pendingImages = listOf(image), pendingFileReferences = listOf(file))

        val plan = plan(initial, "look at this", listOf(image), listOf(file))

        assertTrue(plan.runtimePrompt.contains("## My request:\nlook at this"))
        assertEquals(listOf("file:///tmp/report.txt"), plan.fileReferences.map { it.sourceUri })
        assertEquals(listOf("user-run-1"), plan.messages.map { it.id })
        assertEquals(emptyList<PendingImageUi>(), plan.nextState.pendingImages)
        assertEquals(emptyList<PendingFileReferenceUi>(), plan.nextState.pendingFileReferences)
        assertEquals("", plan.nextState.input)
        assertEquals(listOf("data:image/png;base64,AA=="), plan.userMessage.images)
        assertTrue(plan.userHistoryMessage.contentJson.contains("图片观察已在当前回合使用"))
        assertEquals("user-run-1", plan.userHistoryMessage.messageId)
    }

    @Test
    fun localImageIsKeptForRuntimeWithoutLeakingUriIntoProviderContent() {
        val uri = "content://media/1"
        val image = imageDraft().copy(uri = uri, dataUrl = uri)
        val plan = plan(state().copy(pendingImages = listOf(image)), "look", listOf(image), emptyList())
        assertEquals(listOf(uri), plan.userMessage.images)
        assertEquals(listOf(uri), plan.userHistoryMessage.imageRefs)
        assertFalse(plan.userHistoryMessage.contentJson.contains(uri))
        assertFalse(plan.userHistoryMessage.content.contains(uri))
        assertTrue(plan.runtimePrompt.contains("look"))
        assertEquals(plan.runtimePrompt, plan.userHistoryMessage.content)
    }

    @Test
    fun queuedSendPreservesCurrentComposerDraft() {
        val draftImage = imageDraft("draft")
        val draftFile = fileDraft("draft-file")
        val initial = state().copy(
            input = "new draft remains",
            pendingImages = listOf(draftImage),
            pendingFileReferences = listOf(draftFile),
        )

        val plan = plan(
            state = initial,
            prompt = "queued prompt",
            pendingImages = emptyList(),
            pendingFiles = emptyList(),
            preserveCurrentDraft = true,
        )

        assertEquals("new draft remains", plan.nextState.input)
        assertEquals(listOf(draftImage), plan.nextState.pendingImages)
        assertEquals(listOf(draftFile), plan.nextState.pendingFileReferences)
    }

    @Test
    fun editReplacesMessagesAtBoundaryAndRetainsOptimizationAttemptForSamePrompt() {
        val original = UserMessageUi(
            id = "user-original",
            content = "same request",
            promptOptimizationAttempted = true,
        )
        val state = state().copy(
            messages = listOf(original, UserMessageUi("later", "later")),
            history = listOf(historyMessage("old"), historyMessage("later")),
            journal = listOf(historyMessage("journal-old")),
        )
        val boundary = AgentConversationRevisionReducer.Boundary(
            userMessage = original,
            userMessageIndex = 0,
            historyPrefix = listOf(historyMessage("prefix")),
            journalPrefix = listOf(historyMessage("journal-prefix")),
            laterTurnCount = 1,
            contextWasCompacted = false,
        )

        val plan = plan(state, "same request", editBoundary = boundary)

        assertEquals(listOf("user-original"), plan.messages.map { it.id })
        assertTrue(plan.userMessage.isEdited)
        assertTrue(plan.userMessage.promptOptimizationAttempted)
        assertEquals(listOf(historyMessage("prefix")), plan.history)
        assertEquals(listOf(historyMessage("journal-prefix")), plan.nextState.journal)
        assertNull(plan.nextState.messageEdit)
    }

    @Test
    fun changedPromptDoesNotReuseOptimizationAttemptAndReferencesKeepInputOrder() {
        val original = UserMessageUi("user-original", "old text", promptOptimizationAttempted = true)
        val boundary = AgentConversationRevisionReducer.Boundary(
            userMessage = original,
            userMessageIndex = 0,
            historyPrefix = emptyList(),
            laterTurnCount = 0,
            contextWasCompacted = false,
        )
        val image = imageDraft()
        val first = fileDraft("first", "/tmp/a.txt")
        val second = fileDraft("second", "/tmp/b.txt")

        val plan = plan(state(), "new text", listOf(image), listOf(first, second), boundary)

        assertFalse(plan.userMessage.promptOptimizationAttempted)
        assertEquals(listOf("/tmp/a.txt", "/tmp/b.txt"), plan.fileReferences.map { it.absolutePath })
        assertEquals(listOf(image.dataUrl), plan.userMessage.images)
    }

    private fun plan(
        state: AgentChatHomeUiState,
        prompt: String,
        pendingImages: List<PendingImageUi> = emptyList(),
        pendingFiles: List<PendingFileReferenceUi> = emptyList(),
        editBoundary: AgentConversationRevisionReducer.Boundary? = null,
        preserveCurrentDraft: Boolean = false,
    ) = ChatMessageDispatchPlanner.plan(
        state = state,
        prompt = prompt,
        pendingImages = pendingImages,
        pendingFileReferences = pendingFiles,
        editBoundary = editBoundary,
        preserveCurrentDraft = preserveCurrentDraft,
        selectedSkillIds = listOf("skill-a"),
        runId = "run-1",
        messageId = null,
    )

    private fun state() = AgentChatHomeUiState(
        messages = emptyList(),
        input = "draft",
        isStreaming = false,
        thinkingEnabled = false,
    )

    private fun historyMessage(text: String) = ConversationMessage(role = "user", content = text)

    private fun imageDraft(id: String = "image") = PendingImageUi(
        id = id,
        uri = "data:image/png;base64,AA==",
        dataUrl = "data:image/png;base64,AA==",
        mimeType = "image/png",
    )

    private fun fileDraft(id: String = "file", path: String = "/tmp/report.txt") = PendingFileReferenceUi(
        id = id,
        reference = AgentFileReference(
            displayName = path.substringAfterLast('/'),
            absolutePath = path,
            kind = FileReferenceKind.File,
            sourceUri = "file://$path",
        ),
    )
}
