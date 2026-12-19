package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConversationDatabaseBindingsTest {
    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        val dao = NexoCoreDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(
            ConversationEntity("root", "private-title", false, createdAt = 1L, updatedAt = 2L),
            ConversationEntity("other", "other-title", false, createdAt = 3L, updatedAt = 4L),
        ))
        dao.insertMessages(listOf(
            ConversationMessageEntity("q", "root", 1, "user", "private-question"),
            ConversationMessageEntity("a", "root", 2, "assistant", "private-answer"),
            ConversationMessageEntity("x", "other", 1, "user", "other-question"),
        ))
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun indexOnlyListsUserQuestionsFromSelectedConversation() = runBlocking {
        val rows = ConversationQuestionRepository.index(context, "root")
        assertEquals(listOf("q" to "private-question"), rows.map { it.id to it.label })
    }

    @Test
    fun exportUsesExistingConversationAsRootWithoutDisclosingContent() = runBlocking {
        val uri = Uri.parse("content://fixture/branch-graph")
        val output = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(uri, output)
        assertEquals(1, ConversationBranchExport.export(context, uri, "root", false))
        val text = output.toString("UTF-8")
        val nodes = JSONObject(text).getJSONArray("nodes")
        assertEquals(1, nodes.length())
        assertEquals("root", nodes.getJSONObject(0).getString("conversationId"))
        assertFalse(text.contains("private-"))
        assertFalse(text.contains("other-question"))
    }
}
