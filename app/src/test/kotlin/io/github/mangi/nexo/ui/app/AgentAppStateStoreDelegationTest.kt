package io.github.mangi.nexo.ui.app

import android.app.Application
import android.content.ComponentName
import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.ui.chat.PendingActionKind
import io.github.zhh_lgtm.nexo.ui.chat.workflowDecisions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "en-rUS")
class AgentAppStateStoreDelegationTest {
    private lateinit var context: Context
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(RuntimeEnvironment.getApplication()).declareActionUnbindable(AgentRuntimeWire.ACTION_BIND)
        // Android does not dispatch a disconnect for the caller's own unbind after a rejected bind.
        shadowOf(RuntimeEnvironment.getApplication()).setUnbindServiceCallsOnServiceDisconnected(false)
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(
            ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
        NexoDatabase.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
    }

    @After
    fun tearDown() {
        scope.cancel()
        awaitCondition { job.isCompleted }
        NexoDatabase.closeForTests()
    }

    @Test
    fun newChatClearsGoalAndOverlaysWithoutLosingThePreviousConversationsDecision() {
        val previous = "goal-${System.nanoTime()}"
        val workflows = GoalPlanNotepadStore.get(context)
        val inbox = PendingApprovalInboxService
        try {
            workflows.setMode(previous, WorkflowMode.GOAL)
            val created = workflows.goalManage(
                previous, JSONObject().put("action", "create").put("objective", "核对本周报表"),
            )
            assertTrue(created.toString(), created.getBoolean("ok"))
            val original = workflows.executionSnapshot(previous)
            assertEquals(PendingActionKind.Goal, original.workflowDecisions().single().kind)
            val initial = runBlocking {
                AgentConversationStore.save(
                    context, previous, mapOf(previous to conversation(previous)),
                    mapOf(previous to "周报"), mapOf(previous to 1L),
                )
                AgentConversationStore.loadForUi(context)
            }
            val state = AgentAppState(context, scope, initial)
            val controller = AgentRootController(
                backStack = navBackStackOf(AppRoute.Home),
                scope = scope,
                onSelectConversationState = state::selectConversation,
                onCreateConversationState = state::createConversation,
            )
            assertEquals(WorkflowMode.GOAL, state.homeState.workflowMode)
            inbox.openSheet(previous)
            controller.contextBudgetConversationId = previous
            controller.messageDeleteTarget = MessageMutationTarget("$previous-0", 0)

            controller.createConversation()

            val draft = requireNotNull(state.conversationPaneState.selectedConversationId)
            assertTrue(draft != previous)
            assertEquals(draft, state.sessionBranchStore.state.value.selectedConversationId)
            assertEquals(WorkflowMode.CHAT, state.homeState.workflowMode)
            assertEquals(WorkflowMode.CHAT, state.sessionBranchStore.state.value.activeConversation.workflowMode)
            assertEquals(WorkflowMode.CHAT, state.modelSelectionStore.selectionState.value.workflowMode)
            assertTrue(state.homeState.messages.isEmpty())
            assertFalse(inbox.sheetOpen.value)
            assertNull(controller.contextBudgetConversationId)
            assertNull(controller.messageDeleteTarget)
            val blank = workflows.executionSnapshot(draft)
            assertEquals(draft, blank.scopeId)
            assertNull(blank.goal)
            assertNull(blank.checklist)
            assertTrue(blank.workflowDecisions().isEmpty())

            inbox.openSheet(draft)
            controller.contextBudgetConversationId = draft
            controller.selectConversation(previous)
            awaitCondition {
                state.conversationPaneState.selectedConversationId == previous &&
                    state.homeState.isConversationLoaded && !state.isLoadingConversation
            }
            assertFalse(inbox.sheetOpen.value)
            assertNull(controller.contextBudgetConversationId)
            assertEquals(WorkflowMode.GOAL, state.homeState.workflowMode)
            assertEquals(original, workflows.executionSnapshot(previous))
        } finally {
            inbox.closeSheet()
            workflows.deleteScope(previous)
        }
    }

    @Test
    fun facadeMutationsKeepAllFiveStateFlowsAndComposeSnapshotsInLockstep() {
        runBlocking {
            ProviderRepository.addProvider(
                OpenAiCompatibleProviderSetting(
                    id = "prov-delegation",
                    name = "Delegation",
                    baseUrl = "http://127.0.0.1:1",
                    apiKey = "sk-test",
                    models = listOf(
                        Model(id = "model-1", modelId = "m1", displayName = "Model 1"),
                        Model(id = "model-2", modelId = "m2", displayName = "Model 2"),
                    ),
                ),
            )
            val c1 = conversation("first")
            val c2 = conversation("second")
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "first",
                conversationsById = linkedMapOf("first" to c1, "second" to c2),
                titles = mapOf("first" to "First Chat", "second" to "Second Chat"),
                updatedAt = mapOf("first" to 10L, "second" to 20L),
            )
        }

        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        awaitCondition {
            state.modelPickerState.providerGroups.any { g -> g.models.any { it.id == "model-2" && it.canSelect } }
        }

        // 1. SessionBranchStore StateFlow + Compose snapshot parity.
        state.selectConversation("second")
        awaitCondition { state.conversationPaneState.selectedConversationId == "second" && state.homeState.isConversationLoaded }
        assertEquals("second", state.sessionBranchStore.state.value.selectedConversationId)
        assertEquals(state.homeState, state.sessionBranchStore.state.value.activeConversation)

        // 2. ModelToolSelectionStore StateFlow + Compose snapshot parity.
        state.selectModel("model-2")
        state.updateWorkflowMode(WorkflowMode.PLAN)
        state.updateSelectedSkillIds(listOf("s1", "s2", "s3", "s4"))
        assertEquals("model-2", state.modelPickerState.selectedModel?.id)
        assertEquals("model-2", state.modelSelectionStore.modelPickerStateFlow.value.selectedModel?.id)
        assertEquals("model-2", state.modelSelectionStore.selectionState.value.effectiveModelId)
        assertEquals(WorkflowMode.PLAN, state.modelSelectionStore.selectionState.value.workflowMode)
        assertEquals(listOf("s1", "s2", "s3"), state.modelSelectionStore.selectionState.value.selectedSkillIds)

        // 3. ConversationSearchArchiveStore StateFlow + Compose snapshot parity.
        state.updateSearchQuery("First")
        assertEquals("First", state.searchArchiveStore.archiveState.value.searchQuery)
        assertEquals(listOf("first"), state.searchArchiveStore.paneState.value.conversations.map { it.id })
        assertEquals(state.conversationPaneState, state.searchArchiveStore.paneState.value)
        state.setConversationArchiveViewOpen(true)
        assertTrue(state.searchArchiveStore.archiveState.value.archiveViewOpen)
        assertEquals("", state.searchArchiveStore.archiveState.value.searchQuery)

        // 4. ComposerDraftStore StateFlow parity on incoming share + consumeInputSync.
        state.acceptSharedContent(IncomingShareRequest(text = "shared note"))
        assertEquals("shared note", state.homeState.input)
        assertEquals("shared note", state.composerStore.state.value.inputText)
        val syncVersion = state.homeState.inputSyncVersion
        state.consumeInputSync(state.sessionBranchStore.selectedConversationId, syncVersion, "shared note")
        assertEquals("", state.composerStore.state.value.inputText)

        // 5. ConversationStreamStore StateFlow + preserved reflection seams parity.
        state.selectConversation("first")
        awaitCondition { state.conversationPaneState.selectedConversationId == "first" && state.homeState.isConversationLoaded }
        val reflectedRunStore = AgentAppState::class.java
            .getDeclaredField("runStore")
            .apply { isAccessible = true }
            .get(state) as AgentRunStore
        assertSame(state.streamStore.runStore, reflectedRunStore)

        assertTrue(reflectedRunStore.register("run-reflect", "first"))
        AgentAppState::class.java
            .getDeclaredMethod("setConversationStreaming", String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(state, "run-reflect", true)
        assertEquals(setOf("run-reflect"), state.streamStore.state.value.activeRunIds)
        assertEquals(setOf("first"), state.streamStore.state.value.streamingConversationIds)

        val chatTitleClass = AgentAppState::class.java.declaredClasses.single { it.simpleName == "ChatTitleInput" }
        AgentAppState::class.java
            .getDeclaredMethod("applyRunResult", String::class.java, AgentRuntimeWire.RunResult::class.java, Boolean::class.javaPrimitiveType, chatTitleClass)
            .apply { isAccessible = true }
            .invoke(
                state,
                "run-reflect",
                AgentRuntimeWire.RunResult(
                    runId = "run-reflect",
                    ok = true,
                    content = "settled reply",
                    transcript = listOf(ConversationMessage(role = "assistant", content = "settled reply")),
                ),
                false,
                null,
            )
        awaitCondition { !state.homeState.isStreaming && state.streamStore.state.value.activeRunIds.isEmpty() }
        assertFalse(state.homeState.isStreaming)
    }

    @Test
    fun observeBranchLinksProjectsBranchMetadataWithoutUiDbImports() = runBlocking {
        AgentConversationStore.save(
            context = context,
            selectedConversationId = "root",
            conversationsById = linkedMapOf("root" to conversation("root"), "child" to conversation("child")),
            titles = mapOf("root" to "Root", "child" to "Child"),
            updatedAt = mapOf("root" to 1L, "child" to 2L),
        )
        NexoDatabase.get(context).conversationDao().insertBranch(
            ConversationBranchEntity(
                conversationId = "child",
                familyId = "fam-1",
                parentConversationId = "root",
                sourceConversationId = "root",
                sourceMessageId = "root-0",
                sourceSortIndex = 0,
                createdAt = 2L,
            ),
        )
        val links = AgentConversationStore.observeBranchLinks(context).first()
        assertEquals(1, links.size)
        assertEquals("child", links.single().conversationId)
        assertEquals("fam-1", links.single().familyId)
        assertEquals("root", links.single().parentConversationId)
    }

    private fun conversation(id: String): AgentChatHomeUiState {
        val message = UserMessageUi("$id-0", "message from $id")
        val history = listOf(ConversationMessage(role = "user", content = message.content, messageId = message.id))
        return AgentChatHomeUiState(
            messages = listOf(message),
            history = history,
            journal = history,
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue("Condition timed out", condition())
    }
}
