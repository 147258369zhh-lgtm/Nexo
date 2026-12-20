package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RealtimeMemoryWriteTest {
    private lateinit var db: LearningDatabase
    private lateinit var repository: MemoryReviewRepository
    private val scope = AgentMemoryScope.project("design")

    @Before
    fun setUp() {
        db = LearningDatabase.inMemoryForTests(RuntimeEnvironment.getApplication())
        repository = MemoryReviewRepository(db, clock = { 1_000L })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `new write is immediately active and queryable`() = runBlocking {
        val saved = requireNotNull(write("Use Markdown for reports", origin = MemoryWriteOrigin.INFERRED))

        assertEquals("active", saved.status)
        assertEquals(scope.key, saved.scope)
        assertEquals("Report format", saved.topic)
        assertEquals("Use Markdown for reports", saved.content)
        assertEquals(saved, repository.entry(saved.id))
        assertEquals(listOf(saved), repository.active(listOf(scope)))
    }

    @Test
    fun `equivalent writes deduplicate only within their scope`() = runBlocking {
        val otherScope = AgentMemoryScope.project("documentation")
        val first = requireNotNull(write("Use Markdown for reports"))
        val duplicate = requireNotNull(write("Use  Markdown for reports"))
        val other = requireNotNull(write("Use Markdown for reports", scope = otherScope))

        assertEquals(first.id, duplicate.id)
        assertNotEquals(first.id, other.id)
        assertEquals(listOf(first), repository.active(listOf(scope)))
        assertEquals(listOf(other), repository.active(listOf(otherScope)))
        assertEquals(2, db.memoryDao().entries().size)
    }

    @Test
    fun `same user fact from a different source keeps both sources in history`() = runBlocking {
        val first = requireNotNull(write("Use Markdown for reports"))
        val second = requireNotNull(write("Use  Markdown for reports", source = "message:second"))
        assertNotEquals(first.id, second.id)
        assertEquals(first.id, second.supersedes)
        assertEquals("message:second", second.source)
        assertEquals(first.source, repository.entry(first.id)?.source)
    }

    @Test
    fun `user supersedes a scoped topic and old value remains queryable`() = runBlocking {
        val old = requireNotNull(write("Use Markdown for reports", origin = MemoryWriteOrigin.VERIFIED))
        val unrelated = requireNotNull(write("Use blue for charts", topic = "Chart color"))
        val otherScope = AgentMemoryScope.project("documentation")
        val other = requireNotNull(write("Use Markdown for reports", scope = otherScope))

        val revised = requireNotNull(write("Use plain text for reports"))
        val historical = requireNotNull(repository.entry(old.id))

        assertNotEquals(old.id, revised.id)
        assertEquals("Use plain text for reports", revised.content)
        assertEquals(setOf(revised, unrelated), repository.active(listOf(scope)).toSet())
        assertEquals(listOf(other), repository.active(listOf(otherScope)))
        assertEquals("superseded", historical.status)
        assertEquals(old.content, historical.content)
        assertEquals(listOf(historical), repository.versions(revised.id))
    }

    @Test
    fun `explicit retention change creates a revision even when fact and source are identical`() = runBlocking {
        val owner = AgentMemoryScope.conversation("retention")
        suspend fun save(layer: String, expiry: Long?) = requireNotNull(repository.writeActive(
            owner, layer, "Report format", "Use Markdown", "Use Markdown", "message:fixture", MemoryWriteOrigin.USER, expiry,
        ))
        val first = save("long_term", 10_000L)
        val differentLayer = save("task", 10_000L)
        assertEquals("task", differentLayer.layer)
        assertEquals(first.id, differentLayer.supersedes)
        val newExpiry = save("task", 20_000L)
        assertEquals(20_000L, newExpiry.expiresAt)
        assertEquals(differentLayer.id, newExpiry.supersedes)
        val permanent = save("task", null)
        assertNull(permanent.expiresAt)
        assertEquals(newExpiry.id, permanent.supersedes)
        assertEquals(permanent.id, save("task", null).id)
    }

    @Test
    fun `inferred write cannot replace a user value`() = runBlocking {
        assertInferredWriteRejected(MemoryWriteOrigin.USER)
    }

    @Test
    fun `inferred write cannot replace a verified value`() = runBlocking {
        assertInferredWriteRejected(MemoryWriteOrigin.VERIFIED)
    }

    @Test
    fun `expected version accepts current entry ID and rejects stale ID or timestamp`() = runBlocking {
        val original = requireNotNull(write("Use Markdown for reports"))
        assertNull(write("Use HTML for reports", expectedVersion = original.updatedAt.toString()))
        assertEquals(listOf(original), db.memoryDao().entries())

        val revised = requireNotNull(write("Use plain text for reports", expectedVersion = original.id))
        assertNotEquals(original.id, revised.id)
        assertNull(write("Use HTML for reports", expectedVersion = original.id))

        assertEquals("Use plain text for reports", revised.content)
        assertEquals(listOf(revised), repository.active(listOf(scope)))
        assertEquals(listOf(original.id), repository.versions(revised.id).map { it.id })
        assertEquals(2, db.memoryDao().entries().size)
    }

    @Test
    fun `secret content is rejected without persisting a row`() = runBlocking {
        assertNull(write("API key: fake-test-credential", evidence = "Please store this value"))

        assertTrue(db.memoryDao().entries().isEmpty())
    }

    @Test
    fun `opt out in evidence blocks otherwise safe content`() = runBlocking {
        assertNull(write("Use Markdown for reports", evidence = "Do not remember this preference"))

        assertTrue(db.memoryDao().entries().isEmpty())
    }

    private suspend fun assertInferredWriteRejected(origin: MemoryWriteOrigin) {
        val original = requireNotNull(write("Use Markdown for reports", origin = origin))

        assertNull(write("Use plain text for reports", origin = MemoryWriteOrigin.INFERRED))

        assertEquals(listOf(original), repository.active(listOf(scope)))
        assertEquals(listOf(original), db.memoryDao().entries())
    }

    private suspend fun write(
        content: String,
        scope: AgentMemoryScope = this.scope,
        topic: String = "Report format",
        evidence: String = content,
        source: String = "${scope.key}/message:fixture",
        origin: MemoryWriteOrigin = MemoryWriteOrigin.USER,
        expectedVersion: String? = null,
    ): MemoryEntry? = repository.writeActive(
        scope = scope,
        layer = "core",
        topic = topic,
        content = content,
        evidence = evidence,
        source = source,
        origin = origin,
        expectedVersion = expectedVersion,
    )
}
