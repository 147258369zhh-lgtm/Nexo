package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ChatArtifactVersionsTest {
    private lateinit var context: Context
    private lateinit var store: WorkspaceArtifactStore
    private val index get() = File(context.filesDir, "workspace-artifacts.json")

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        index.delete()
        store = WorkspaceArtifactStore(context)
    }

    @After fun tearDown() {
        store.list(100).filter { it.kind == "chat-canvas" }.forEach {
            File(WorkspaceLayout.workspace(context.filesDir), it.path).delete()
        }
        index.delete()
    }

    @Test fun capturesClosedBlocksAndMatchesWithinTheirConversation() = runBlocking {
        val html = "<html><body>Hello</body></html>"
        val mermaid = "graph TD\nA-->B"
        val message = "```html\n$html\n```\n```mermaid\n$mermaid\n```\n```html\nincomplete"
        ChatArtifactVersions.capture(context, "run-1", "conversation", "chat-1", message)
        ChatArtifactVersions.capture(context, "run-1", "conversation", "chat-1", message)
        val records = store.forSubject("conversation", "chat-1")
        assertEquals(2, records.size)
        val htmlId = ChatArtifactVersions.match(context, "chat-1", html, "html")
        val mermaidId = ChatArtifactVersions.match(context, "chat-1", mermaid, "mermaid")
        assertTrue(records.any { it.id == htmlId && it.mediaType == "text/html" })
        assertTrue(records.any { it.id == mermaidId })
        assertNull(ChatArtifactVersions.match(context, "chat-2", html, "html"))
        assertNull(ChatArtifactVersions.match(context, "chat-1", "incomplete", "html"))
        assertEquals(html, VerifiedArtifactFiles(context).readText(htmlId!!))
        ChatArtifactVersions.capture(context, "run-1", "conversation", "chat-2", "```html\n$html\n```")
        assertNotEquals(htmlId, ChatArtifactVersions.match(context, "chat-2", html, "html"))
    }

    @Test fun unrelatedAndReorderedWorksDoNotShareVersions() = runBlocking {
        val alpha = "<html><title>Alpha</title>first</html>"
        val beta = "<html><title>Beta</title>second</html>"
        val revised = alpha.replace("first", "revised")
        val one = "<html>one</html>"
        val two = "<html>two</html>"
        fun batch(vararg values: String) = values.joinToString("\n") { "```html\n$it\n```" }
        ChatArtifactVersions.capture(context, "a", "conversation", "chat", batch(alpha, beta, one), 10L)
        ChatArtifactVersions.capture(context, "b", "conversation", "chat", batch(beta, revised, two), 20L)
        suspend fun id(code: String) = ChatArtifactVersions.match(context, "chat", code, "html")!!
        assertEquals(listOf(id(alpha), id(revised)), ChatArtifactVersions.siblings(context, id(revised)))
        assertEquals(listOf(id(one)), ChatArtifactVersions.siblings(context, id(one)))
        assertEquals(listOf(id(two)), ChatArtifactVersions.siblings(context, id(two)))
    }

    @Test fun versionsAreOrderedAndInvalidFilesCannotMatch() = runBlocking {
        val first = "<html>first</html>"
        val second = "<html>second</html>"
        ChatArtifactVersions.capture(context, "run-1", "conversation", "chat", "```html filename=demo.html\n$first\n```", now = 100L)
        val firstId = ChatArtifactVersions.match(context, "chat", first, "html")!!
        ChatArtifactVersions.capture(context, "run-2", "conversation", "chat", "```html filename=demo.html\n$second\n```", now = 101L)
        val secondId = ChatArtifactVersions.match(context, "chat", second, "html")!!
        assertEquals(listOf(firstId, secondId), ChatArtifactVersions.siblings(context, secondId))
        val firstRecord = store.find(firstId)!!
        File(WorkspaceLayout.workspace(context.filesDir), firstRecord.path).writeText("tampered")
        assertNull(ChatArtifactVersions.match(context, "chat", first, "html"))
        store.updateStatus(secondId, WorkspaceArtifact.STATUS_FAILED)
        assertNull(ChatArtifactVersions.match(context, "chat", second, "html"))
        assertTrue(runCatching { VerifiedArtifactFiles(context).readText(secondId) }.isFailure)
        assertEquals(listOf(firstId), ChatArtifactVersions.siblings(context, firstId))
    }
}
