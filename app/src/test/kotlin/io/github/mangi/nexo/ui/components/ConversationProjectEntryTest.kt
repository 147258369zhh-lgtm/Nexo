package io.github.mangi.nexo.ui.components

import android.app.Application
import android.content.Context
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.projects.ProjectDatabase
import io.github.mangi.nexo.fork.projects.ProjectDraft
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.model.ConversationModeUi
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.screens.memory.MemoryLearningPresentationTest.Panel
import io.github.zhh_lgtm.nexo.ui.chat.DevelopmentProjectForm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w420dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationProjectEntryTest {
    @Test fun developmentProjectFormKeepsSeparateValuesAcrossSourceSwitches() {
        var created: Pair<Boolean, String>? = null
        Panel { DevelopmentProjectForm(false, {}, { github, input -> created = github to input }) }.use { panel ->
            panel.click("本机工作区")
            panel.await { "输入项目名" in panel.texts() }
            panel.editFirstTextField("Local demo")
            panel.click("返回来源选择")
            panel.click("GitHub 仓库")
            panel.await { "https://github.com/owner/repo" in panel.texts() }
            panel.editFirstTextField("https://github.com/acme/repo")
            panel.click("返回来源选择")
            panel.click("本机工作区")
            panel.await { "Local demo" in panel.editableTexts() }
            panel.click("继续")
            assertEquals(false to "Local demo", created)
            panel.click("返回来源选择")
            panel.click("GitHub 仓库")
            panel.await { "https://github.com/acme/repo" in panel.editableTexts() }
            panel.click("继续")
        }
        assertEquals(true to "https://github.com/acme/repo", created)
    }
    private lateinit var context: Context
    private lateinit var projectId: String
    private val projectName = "Drawer project"
    private val chat = ConversationSummaryUi("drawer-chat", "Drawer chat", "", "", mode = ConversationModeUi.Chat)
    private val newChats = mutableListOf<String>()

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        resetDatabase()
        runBlocking(Dispatchers.IO) {
            NexoDatabase.get(context).conversationDao().insertConversations(
                listOf(ConversationEntity(chat.id, chat.title, false, createdAt = 10, updatedAt = 20)),
            )
            projectId = ProjectRepository.create(
                context, ProjectDraft(projectName, "app", "logical:drawer-test", "Workspace", "APP_WORKSPACE"),
            )
        }
    }

    @After fun resetDatabase() {
        ProjectDatabase.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test fun chatMenuBindsExistingProjectWithOneConfirmation() {
        drawer().use { panel ->
            panel.await { "会话操作" in panel.descriptions() }
            panel.clickDescription("会话操作")
            panel.click("关联项目")
            panel.await { projectName in panel.texts() }
            panel.click(projectName)
            panel.click("关联到此会话")
            panel.await { binding()?.projectId == projectId }
            assertEquals(emptyList<String>(), newChats)
        }
    }

    @Test fun boundGroupCreatesForCorrectProjectAndConfirmsUnbind() {
        runBlocking(Dispatchers.IO) {
            ProjectRepository.bindSubject(context, projectId, ProjectSubjectType.CONVERSATION, chat.id)
        }
        drawer().use { panel ->
            panel.await { "新建项目会话" in panel.descriptions() && "会话操作" in panel.descriptions() }
            panel.clickDescription("新建项目会话")
            assertEquals(listOf(projectId), newChats)
            panel.clickDescription("会话操作")
            panel.await { panel.texts().containsAll(listOf("更换项目", "解除关联")) }
            assertFalse("关联项目" in panel.texts())
            panel.click("解除关联")
            panel.await { "解除此会话的项目关联？消息、项目和文件将保留。" in panel.texts() }
            assertEquals(projectId, binding()?.projectId)
            panel.click("解除关联")
            panel.await { binding() == null }
        }
    }

    @Test fun drawerCreateOpensSourceChoices() {
        drawer().use { panel ->
            panel.clickDescription("新建项目")
            panel.await { panel.texts().containsAll(listOf("本机工作区", "手机目录", "GitHub 仓库")) }
            panel.click("GitHub 仓库")
            panel.await { "GitHub 仓库地址" in panel.texts() }
            panel.click("返回来源选择")
            panel.click("本机工作区")
            panel.await { "本地项目名" in panel.texts() }
            assertEquals(emptyList<String>(), newChats)
            assertNull(binding())
        }
    }

    private fun binding() = runBlocking(Dispatchers.IO) {
        ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, chat.id)
    }

    private fun drawer(): Panel {
        val rows = listOf(chat)
        val state = ConversationPaneUiState(rows, chat.id, "", unfilteredConversations = rows)
        return Panel {
            ConversationPanePanel(
                state = state,
                width = 380.dp,
                listState = rememberLazyListState(),
                onSearchChange = {},
                onCreateProjectConversation = { newChats += it },
                onConversationSelected = { error("Unexpected selection of $it") },
                onConversationTogglePin = {}, onConversationRename = {}, onConversationExport = {},
                onConversationDelete = {}, onConversationSwipeDelete = {}, onConversationArchive = {},
                onConversationRestore = {}, onConversationMoveToFolder = {},
                onOpenMeetingRoom = {}, onMeetingRoomRename = {}, onMeetingRoomTogglePin = {},
                onMeetingRoomExport = {}, onMeetingRoomDelete = {}, onMeetingRoomArchiveChange = { _, _ -> },
                onCreateFolder = {}, onRenameFolder = {}, onArchiveViewChange = {},
                onPaneModeChange = { _, _ -> }, onOpenSettings = {}, onOpenModelProviders = {},
                onOpenTools = {}, onOpenSkills = {}, onOpenCharacters = {}, onOpenPermissions = {},
                activityAnimationEnabled = false,
            )
        }
    }
}
