package io.github.mangi.nexo.agent.memory.kb

import android.app.Application
import io.github.mangi.nexo.data.repository.WorkspaceArtifactStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class KnowledgeSourceLedgerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val store get() = WorkspaceArtifactStore(context)

    @Before fun reset() = DatabaseRegistry.deleteAllForTests(context)
    @After fun close() = DatabaseRegistry.deleteAllForTests(context)

    @Test fun sourceReferencesFollowReplacementAndDeletionWithoutDeletingInputs() = runBlocking(Dispatchers.IO) {
        val first = File.createTempFile("knowledge-first", ".txt", context.cacheDir).apply { writeText("first") }
        val second = File.createTempFile("knowledge-second", ".txt", context.cacheDir).apply { writeText("second") }
        val original = KnowledgeBaseRepository.ingestMarkdown(context, "First", "first", "local_file", first.toURI().toString())
        val duplicate = KnowledgeBaseRepository.ingestMarkdown(context, "Duplicate", "first", "local_file", first.toURI().toString())
        assertEquals(2, store.list(1000).count { it.runId == "knowledge-import" })
        KnowledgeBaseRepository.ingestMarkdown(context, "Second", "second", "local_file", second.toURI().toString(), existingId = original.id)
        assertEquals(2, store.list(1000).count { it.runId == "knowledge-import" })
        KnowledgeBaseRepository.deleteDocument(context, duplicate.id)
        KnowledgeBaseRepository.deleteDocument(context, original.id)
        assertTrue(store.list(1000).none { it.runId == "knowledge-import" })
        assertTrue(first.isFile)
        assertTrue(second.isFile)
        assertTrue(first.delete())
        assertTrue(second.delete())
    }
    @Test fun reconcileRestoresMissingAndRemovesStaleSourcesWhilePreservingOtherArtifacts() = runBlocking(Dispatchers.IO) {
        val source = File.createTempFile("knowledge-reconcile", ".txt", context.cacheDir)
        val first = KnowledgeBaseRepository.ingestMarkdown(context, "First", "first", "local_file", source.toURI().toString())
        val stale = KnowledgeBaseRepository.ingestMarkdown(context, "Stale", "stale", "local_file", source.toURI().toString())
        val refs = store.list(10_000).filter { it.runId == "knowledge-import" }
        val firstRef = refs.single { it.label == "First" }
        val staleRef = refs.single { it.label == "Stale" }
        store.remove(firstRef.id)
        NexoCoreDatabase.get(context).knowledgeBaseDao().deleteDocument(stale.id)
        store.record(id = "other-reconcile", runId = "other", path = "other.txt")

        KnowledgeBaseRepository.reconcileSources(context)
        KnowledgeBaseRepository.reconcileSources(context)

        assertEquals("First", store.find(firstRef.id)?.label)
        assertEquals(null, store.find(staleRef.id))
        assertTrue(store.find("other-reconcile") != null)
        assertTrue(source.isFile)
        KnowledgeBaseRepository.deleteDocument(context, first.id)
        store.remove("other-reconcile")
        assertTrue(source.delete())
    }

}
