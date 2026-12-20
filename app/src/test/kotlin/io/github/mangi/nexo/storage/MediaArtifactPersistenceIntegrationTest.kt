package io.github.mangi.nexo.storage

import androidx.room.support.getSupportWrapper
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.application.conversation.AgentConversationPersistence
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.UserMessageUi
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MediaArtifactPersistenceIntegrationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        clearMediaArtifacts()
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
        clearMediaArtifacts()
    }

    @Test
    fun conversationStoreExternalizesInlineImagesBeforePersistingToCoreDb() = runBlocking {
        val rawBytes = byteArrayOf(11, 22, 33, 44, 55, 66)
        val inlineUri = "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(rawBytes)}"
        val convId = "conv-media-test"
        val state = AgentChatHomeUiState(
            input = "",
            messages = listOf(UserMessageUi(id = "msg-1", content = "look", images = listOf(inlineUri))),
            isStreaming = false,
            thinkingEnabled = false,
        )
        val snapshot = AgentConversationStore.Snapshot(
            selectedConversationId = convId,
            conversationsById = mapOf(convId to state),
            titles = mapOf(convId to "Media"),
            updatedAt = mapOf(convId to 123L),
        )
        AgentConversationPersistence().save(context, snapshot)

        val storedJson = NexoCoreDatabase.get(context).getSupportWrapper()
            .query("SELECT images_json FROM conversation_messages WHERE id = 'msg-1'")
            .use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getString(0)
            }
        assertFalse("DB must not retain inline base64 data:image URI: $storedJson", storedJson.contains("data:image/"))
        val storedRef = org.json.JSONArray(storedJson).getString(0)
        assertTrue("DB must store nexo-media:// reference: $storedJson", MediaArtifactStore.isMediaRef(storedRef))

        val loaded = checkNotNull(AgentConversationStore.loadConversation(context, convId))
        val restoredRef = (loaded.messages.single() as UserMessageUi).images.single()
        assertTrue(MediaArtifactStore.isMediaRef(restoredRef))
        assertTrue(rawBytes.contentEquals(MediaArtifactStore.readBytes(context, restoredRef)))
    }

    private fun clearMediaArtifacts() {
        File(context.filesDir, MediaArtifactStore.MEDIA_DIR_NAME).deleteRecursively()
    }
}
