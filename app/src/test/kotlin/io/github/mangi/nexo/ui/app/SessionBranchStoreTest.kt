package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.application.conversation.ConversationBranchDraft
import io.github.mangi.nexo.application.conversation.ConversationBranchLink
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.fork.conversations.ConversationExtensionSnapshot
import io.github.mangi.nexo.fork.conversations.ConversationFolder
import io.github.mangi.nexo.fork.conversations.ConversationFolderException
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionBranchStoreTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun unsubmittedDraftHasStableIdentityWhileEmptyShellAndLateCallbacksStayIsolated() {
        val persister = FakePersister()
        val storage = FakeSessionBranchStorage()
        val store = createStore(persister, storage)
        store.createConversation()
        val empty = requireNotNull(store.selectedConversationId)
        store.createConversation()
        val first = requireNotNull(store.selectedConversationId)
        assertTrue(first != empty)
        assertFalse(empty in store.conversationsById)
        assertFalse(first in persister.enqueuedSnapshots.last().conversationsById)
        storage.editing = first
        store.selectConversation("c1")
        assertTrue(first in persister.enqueuedSnapshots.last().conversationsById)
        store.selectConversation(first)
        store.updateCurrentConversation(store.homeState.copy(modelId = "pinned", selectedSkillIds = listOf("a")))
        store.createConversation()
        val second = requireNotNull(store.selectedConversationId)
        store.applyLoadedAttachmentDraft(empty, store.homeState.copy(input = "orphan"))
        store.applyLoadedAttachmentDraft(first, store.conversationsById.getValue(first).copy(input = "late"))
        assertEquals(second, store.state.value.selectedConversationId)
        assertEquals("", store.homeState.input)
        assertNull(store.homeState.modelId)
        assertTrue(store.homeState.selectedSkillIds.isEmpty())
        store.selectConversation(first)
        assertEquals("late", store.homeState.input)
        assertEquals("pinned", store.homeState.modelId)
        assertEquals(listOf("a"), store.homeState.selectedSkillIds)
        assertFalse(second in store.conversationsById)
    }

    @Test
    fun projectBindingPublishesOnlyTheSelectedDraft() = runBlocking {
        val persister = FakePersister()
        val store = createStore(persister, FakeSessionBranchStorage())
        store.createConversation()
        val first = requireNotNull(store.selectedConversationId)
        assertFalse(first in store.publishedConversations)
        store.persistForProject(first)
        assertTrue(first in persister.enqueuedSnapshots.last().conversationsById)
        store.createConversation()
        val next = requireNotNull(store.selectedConversationId)
        assertTrue(runCatching { store.persistForProject(first) }.exceptionOrNull() is IllegalStateException)
        assertFalse(next in store.publishedConversations)
    }

    @Test
    fun skillOnlyDraftIsDurableBeforeTheFirstMessage() {
        val persister = FakePersister()
        val store = createStore(persister, FakeSessionBranchStorage())
        store.createConversation()
        val id = requireNotNull(store.selectedConversationId)
        store.updateCurrentConversation(store.homeState.copy(selectedSkillIds = listOf("local")), false)
        val saved = persister.enqueuedSnapshots.last()
        assertEquals(id, saved.selectedConversationId)
        assertEquals(listOf("local"), saved.conversationsById.getValue(id).selectedSkillIds)
    }
    @Test
    fun lateDraftRestoreCannotReplaceSelectedOrRecreateDeletedConversation() {
        val store = createStore(FakePersister(), FakeSessionBranchStorage())
        val original = store.homeState
        val lateDraft = original.copy(input = "old draft")

        store.applyLoadedAttachmentDraft(null, lateDraft)
        assertEquals("c1", store.selectedConversationId)
        assertEquals(original, store.homeState)

        store.deleteSettledConversation("c2")
        store.applyLoadedAttachmentDraft("c2", lateDraft)
        assertFalse("c2" in store.conversationsById)
        assertEquals(original, store.homeState)
    }

    @Test
    fun clearingBackgroundConversationKeepsCurrentSelectionAndState() {
        val store = createStore(FakePersister(), FakeSessionBranchStorage())
        val original = store.homeState

        store.removeEmptiedConversation("c2")

        assertEquals("c1", store.selectedConversationId)
        assertEquals(original, store.homeState)
        assertEquals("c1", store.state.value.selectedConversationId)
        assertEquals(original, store.state.value.activeConversation)
        assertFalse("c2" in store.conversationsById)
    }

    @Test
    fun detachingOnlyCurrentConversationPersistsAndLateRefreshCannotRebindIt() {
        val persister = FakePersister()
        val storage = FakeSessionBranchStorage()
        val store = createStore(persister, storage)
        val role = RoleplayBinding("character", "{}", "测试角色")
        val original = store.homeState.copy(roleplay = role)
        store.updateConversation("c1", original)
        store.updateConversation("c2", store.conversationsById.getValue("c2").copy(roleplay = role))
        store.detachCharacter("c2", role.characterId)
        store.detachCharacter("c1", "different")
        store.ports.activeRunIdForConversation = { "run" }
        store.detachCharacter("c1", role.characterId)
        assertEquals(role, store.homeState.roleplay)
        assertTrue(persister.enqueuedSnapshots.isEmpty())
        store.ports.activeRunIdForConversation = { null }
        store.detachCharacter("c1", role.characterId)
        val saved = persister.enqueuedSnapshots.single()
        assertEquals("c1", saved.selectedConversationId)
        assertNull(store.homeState.roleplay)
        assertEquals(original.messages, store.homeState.messages)
        val reopened = SessionBranchStore(scope, saved, false, persister, storage, Dispatchers.Unconfined, Dispatchers.Unconfined)
        assertNull(reopened.homeState.roleplay)
        assertEquals(role, reopened.conversationsById.getValue("c2").roleplay)
        reopened.ports.activeRunIdForConversation = { "run" }
        assertNull(reopened.refreshCharacterForRun("c1", "run", role, role.copy(characterName = "旧回调")))
        assertNull(reopened.refreshCharacterForRun("c2", "stale", role, role.copy(characterName = "旧回调")))
        assertNotNull(reopened.refreshCharacterForRun("c2", "run", role, role.copy(characterName = "新名称")))
        assertNull(reopened.homeState.roleplay)
    }

    @Test
    fun pinToggleRenameAndAutoTitleInvalidationUpdateStateAndPersist() {
        val persister = FakePersister()
        val storage = FakeSessionBranchStorage()
        val store = createStore(persister, storage)
        val invalidatedAutoTitles = mutableListOf<String>()
        var summaryRefreshes = 0
        store.ports.onInvalidateAutoTitle = { invalidatedAutoTitles += it }
        store.ports.onSummariesChanged = { summaryRefreshes++ }

        // Pin & unpin return persistence deferred only when state actually changes.
        assertNotNull(store.setConversationPinned("c2", true))
        assertTrue("c2" in store.conversationPinnedIds)
        assertNull(store.setConversationPinned("c2", true))
        assertNull(store.setConversationPinned("missing", true))

        store.toggleConversationPin("c2")
        assertFalse("c2" in store.conversationPinnedIds)

        // Ordering helper places pinned items ahead of newer unpinned items.
        store.setConversationPinned("c1", true)
        val ordered = ConversationSummaryOrder().ids(
            input = linkedSetOf("c1", "c2"),
            pinned = store.conversationPinnedIds,
            time = { id -> if (id == "c1") 10L else 100L },
        )
        assertEquals(listOf("c1", "c2"), ordered.ids)

        // Rename trims whitespace, ignores blank, invalidates auto-title, and persists.
        val beforeCount = persister.enqueuedSnapshots.size
        store.renameConversation("c1", "   ")
        assertEquals("First", store.conversationTitles["c1"])
        assertEquals(beforeCount, persister.enqueuedSnapshots.size)

        store.renameConversation("c1", "  Renamed Chat  ")
        assertEquals("Renamed Chat", store.conversationTitles["c1"])
        assertEquals(listOf("c1"), invalidatedAutoTitles)
        assertTrue(summaryRefreshes > 0)
        assertEquals(beforeCount + 1, persister.enqueuedSnapshots.size)
    }

    @Test
    fun folderCrudDelegationAndBranchLinkProjection() = runBlocking {
        val persister = FakePersister()
        val storage = FakeSessionBranchStorage()
        val store = createStore(persister, storage)
        var summaryRefreshes = 0
        store.ports.onSummariesChanged = { summaryRefreshes++ }

        val folder = ConversationFolder("f-1", "Work", sortOrder = 1L, createdAt = 1L, updatedAt = 1L)
        store.applyExtensionsSnapshot(ConversationExtensionSnapshot(folders = listOf(folder)))
        assertEquals(1, store.state.value.folders.size)
        assertEquals("Work", store.state.value.folders.single().name)

        assertEquals("folder-new", store.createConversationFolder("Ideas", parentId = "f-1"))
        store.renameConversationFolder("f-1", "Projects")
        store.setConversationFolderPinned("f-1", true)
        store.moveConversationToFolder("c1", "f-1")
        store.moveConversationFolder("f-1", null)
        store.deleteConversationFolder("f-1")

        assertEquals(
            listOf(
                "create:Ideas:f-1",
                "rename:f-1:Projects",
                "pin:f-1:true",
                "moveConv:c1:f-1",
                "moveFolder:f-1:null",
                "delete:f-1",
            ),
            storage.folderOps,
        )

        val missingRenameError = runCatching { store.renameConversationFolder("unknown", "X") }.exceptionOrNull()
        assertTrue(missingRenameError is ConversationFolderException)

        // Branch link projection stores ConversationBranchLink without data.db dependency.
        val refreshesBefore = summaryRefreshes
        val link = ConversationBranchLink(conversationId = "c2", familyId = "fam-1", parentConversationId = "c1")
        store.applyBranchLinks(listOf(link))
        assertEquals(link, store.conversationBranches["c2"])
        assertEquals(refreshesBefore + 1, summaryRefreshes)
    }

    @Test
    fun branchCreationStateTransitionsAndCancellationGuard() {
        val persister = FakePersister()
        val storage = FakeSessionBranchStorage()
        val store = createStore(persister, storage)

        // 1. Cancellation succeeds while suspended in read-history phase (canCancelBranch == true).
        val readGate = CompletableDeferred<AgentConversationStore.BranchSource>()
        storage.branchSourceGate = readGate
        store.createConversationBranch("m-1")
        assertTrue(store.isCreatingConversationBranch)
        assertTrue(store.canCancelConversationBranch)
        assertTrue(store.state.value.isCreatingBranch)
        assertTrue(store.state.value.canCancelBranch)
        assertEquals(R.string.branch_stage_read_history, store.state.value.branchPhaseRes)

        store.cancelConversationBranch()
        assertFalse(store.isCreatingConversationBranch)
        assertFalse(store.canCancelConversationBranch)
        assertFalse(store.state.value.isCreatingBranch)

        // 2. Full completion transitions through non-cancellable commit phase and selects child.
        val childState = AgentChatHomeUiState(
            messages = listOf(UserMessageUi("m-1-copy", "hello")),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
        val childNode = ConversationBranchEntity(
            conversationId = "branch-child",
            familyId = "fam-1",
            parentConversationId = "c1",
            sourceConversationId = "c1",
            sourceMessageId = "m-1",
            sourceSortIndex = 0,
            historyMode = "journal",
            createdAt = 500L,
        )
        storage.branchSourceGate = null
        storage.nextBranchPlan = AgentConversationBranchPlanner.Plan(
            state = childState,
            draft = ConversationBranchDraft(node = childNode, root = null, origins = emptyList()),
        )
        val inheritGate = CompletableDeferred<Boolean>()
        storage.ensureBranchSetupGate = inheritGate

        store.createConversationBranch("m-1")
        // Now paused in inherit_settings phase: cancellation must be guarded off.
        assertTrue(store.state.value.isCreatingBranch)
        assertFalse(store.state.value.canCancelBranch)
        assertEquals(R.string.branch_stage_inherit_settings, store.state.value.branchPhaseRes)
        store.cancelConversationBranch()
        assertTrue(store.state.value.isCreatingBranch)

        inheritGate.complete(true)
        assertFalse(store.state.value.isCreatingBranch)
        assertEquals("branch-child", store.selectedConversationId)
        assertEquals("branch-child", store.state.value.selectedConversationId)
        assertEquals(R.string.branch_created, storage.lastToastRes)
    }

    private fun createStore(
        persister: FakePersister,
        storage: FakeSessionBranchStorage,
    ): SessionBranchStore {
        val c1 = AgentChatHomeUiState(
            messages = listOf(UserMessageUi("m-1", "hello")),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
        val c2 = AgentChatHomeUiState(
            messages = listOf(UserMessageUi("m-2", "world")),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
        val snapshot = AgentConversationStore.Snapshot(
            selectedConversationId = "c1",
            conversationsById = linkedMapOf("c1" to c1, "c2" to c2),
            titles = mapOf("c1" to "First", "c2" to "Second"),
            updatedAt = mapOf("c1" to 10L, "c2" to 20L),
        )
        return SessionBranchStore(
            scope = scope,
            initialConversations = snapshot,
            defaultThinkingEnabled = false,
            snapshotPersister = persister,
            storage = storage,
            ioDispatcher = Dispatchers.Unconfined,
            mainImmediateDispatcher = Dispatchers.Unconfined,
        )
    }

    private class FakePersister : ConversationSnapshotPersister {
        val enqueuedSnapshots = mutableListOf<AgentConversationStore.Snapshot>()
        override suspend fun awaitPending() = Unit
        override fun pauseForRestore(): Job? = null
        override fun replaceRestoreBaseline(snapshot: AgentConversationStore.Snapshot) = Unit
        override fun resumeAfterRestore() = Unit
        override suspend fun adoptConversation(
            id: String,
            state: AgentChatHomeUiState,
            title: String,
            updatedAt: Long,
            isPinned: Boolean,
            shouldAdopt: () -> Boolean,
        ): Boolean = true
        override suspend fun forgetConversation(id: String) = Unit
        override fun enqueue(
            snapshot: AgentConversationStore.Snapshot,
            afterCommit: (() -> Unit)?,
            releaseWindows: suspend (Map<String, AgentChatHomeUiState>) -> Unit,
        ): Deferred<Boolean> {
            enqueuedSnapshots += snapshot
            afterCommit?.invoke()
            return CompletableDeferred(true)
        }
    }

    private class FakeSessionBranchStorage : SessionBranchStorage {
        var editing: String? = null
        override fun hasPendingInput(id: String) = editing == id
        val folderOps = mutableListOf<String>()
        var branchSourceGate: CompletableDeferred<AgentConversationStore.BranchSource>? = null
        var nextBranchPlan: AgentConversationBranchPlanner.Plan? = null
        var ensureBranchSetupGate: CompletableDeferred<Boolean>? = null
        var lastToastRes: Int? = null

        override suspend fun ensureExtensions(ids: Collection<String>, defaultLastActiveAt: Long, lastActiveAt: (String) -> Long?) = Unit
        override fun observeExtensions(): Flow<ConversationExtensionSnapshot> = MutableStateFlow(ConversationExtensionSnapshot())
        override fun observeBranchLinks(): Flow<List<ConversationBranchLink>> = MutableStateFlow(emptyList())
        override suspend fun touchConversation(conversationId: String) = Unit
        override suspend fun recordMessageActivity(conversationId: String, now: Long) = Unit
        override suspend fun createFolder(name: String, parentId: String?): String {
            folderOps += "create:$name:$parentId"
            return "folder-new"
        }
        override suspend fun renameFolder(folder: ConversationFolder, name: String) {
            folderOps += "rename:${folder.id}:$name"
        }
        override suspend fun setFolderPinned(folderId: String, pinned: Boolean) {
            folderOps += "pin:$folderId:$pinned"
        }
        override suspend fun moveConversation(conversationId: String, folderId: String?) {
            folderOps += "moveConv:$conversationId:$folderId"
        }
        override suspend fun moveFolder(folderId: String, parentId: String?) {
            folderOps += "moveFolder:$folderId:$parentId"
        }
        override suspend fun deleteFolder(folderId: String) {
            folderOps += "delete:$folderId"
        }
        override suspend fun loadConversation(conversationId: String): AgentChatHomeUiState? = null
        override suspend fun loadWorkflowMode(conversationId: String): WorkflowMode = WorkflowMode.CHAT
        override suspend fun loadEarlierMessages(conversationId: String, before: Int) =
            AgentConversationStore.MessagePage(emptyList(), 0, false)
        override suspend fun loadRecentMessages(conversationId: String) =
            AgentConversationStore.MessagePage(emptyList(), 0, false)
        override suspend fun loadRoleplayMessageContents(conversationId: String, ids: Set<String>) = emptyMap<String, String>()
        override suspend fun loadBranchSource(conversationId: String, messageId: String): AgentConversationStore.BranchSource {
            branchSourceGate?.let { return it.await() }
            return AgentConversationStore.BranchSource(
                messages = listOf(UserMessageUi(messageId, "hello")),
                positions = mapOf(messageId to 0),
                node = null,
                verifiedPrefix = true,
            )
        }
        override suspend fun planBranch(
            sourceId: String,
            source: AgentChatHomeUiState,
            stored: AgentConversationStore.BranchSource,
            messageId: String,
        ): AgentConversationBranchPlanner.Plan = requireNotNull(nextBranchPlan)
        override suspend fun ensureBranchSetup(conversationId: String): Boolean =
            ensureBranchSetupGate?.await() ?: true
        override fun bindNewConversationDefault(conversationId: String): Boolean = true
        override fun unbindPrompt(conversationId: String): Boolean = true
        override fun requestRemoveBrowserSession(conversationId: String) = Unit
        override suspend fun cleanupDeletedConversation(conversationId: String) = Unit
        override suspend fun loadBackupSnapshot() = AgentConversationStore.Snapshot(null, emptyMap(), emptyMap(), emptyMap())
        override fun unnamedTitle(): String = "Unnamed"
        override fun branchTitleFrom(sourceTitle: String): String = "$sourceTitle (Branch)"
        override fun unavailableModelNotice(displayName: String): String = displayName
        override fun showToastRes(resId: Int, long: Boolean) { lastToastRes = resId }
        override fun showToastText(text: String, long: Boolean) = Unit
    }
}
