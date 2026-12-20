package io.github.mangi.nexo.ui.app

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class WorkspaceArtifactStoreTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "workspace-artifacts.json").delete()
    }

    @After fun tearDown() { File(context.filesDir, "workspace-artifacts.json").delete() }

    @Test fun recordsSurviveReloadAndStatusUpdateIsAtomic() {
        val first = WorkspaceArtifactStore(context).record("run-1", "reports/result.md", now = 10)
        val before = WorkspaceArtifactStore(context).list().single()
        assertEquals(WorkspaceArtifact.STATUS_PENDING, before.status)
        assertTrue(WorkspaceArtifactStore(context).updateStatus(first.id, WorkspaceArtifact.STATUS_VERIFIED, now = 20))
        val restored = WorkspaceArtifactStore(context).list().single()
        assertEquals(WorkspaceArtifact.STATUS_VERIFIED, restored.status)
        assertEquals(20L, restored.verifiedAt)
    }

    @Test fun successfulWritesNotifyOtherStoreInstances() {
        val observer = WorkspaceArtifactStore(context).changes()
        val initial = observer.value
        val writer = WorkspaceArtifactStore(context)
        val item = writer.record("run-1", "reports/result.md")
        assertTrue(observer.value > initial)
        val afterRecord = observer.value
        writer.updateStatus(item.id, WorkspaceArtifact.STATUS_VERIFIED)
        assertTrue(observer.value > afterRecord)
        val afterUpdate = observer.value
        assertFalse(writer.remove("missing"))
        assertEquals(afterUpdate, observer.value)
    }

    @Test fun invalidPathsAndUnknownRecordsAreRejected() {
        val store = WorkspaceArtifactStore(context)
        assertFalse(store.remove("missing"))
        runCatching { store.record("run", "../outside") }.onSuccess { error("expected invalid path") }
        val file = File(context.filesDir, "workspace-artifacts.json")
        file.writeText("[{\"path\":\"ok.txt\"},{\"runId\":\"run\",\"path\":\"ok.txt\"}]")
        assertNotNull(store.list().singleOrNull())
    }

    @Test fun taskAndSubjectQueriesDoNotLoseOlderMatchesToTheGlobalLimit() {
        val entries = org.json.JSONArray()
        fun add(id: String, run: String, createdAt: Int, subject: String? = null) {
            entries.put(org.json.JSONObject().put("id", id).put("runId", run).put("path", "$id.txt")
                .put("createdAt", createdAt).put("subjectType", "conversation").put("subjectId", subject))
        }
        add("a-direct", "underlying", 1, "chat")
        add("b-step", "task:step-2", 2, "chat")
        add("c-other", "task-2:step-2", 3)
        repeat(10_001) { add("other-$it", "unrelated", it + 4) }
        File(context.filesDir, "workspace-artifacts.json").writeText(entries.toString())
        val store = WorkspaceArtifactStore(context)
        assertTrue(store.list(10_000).none { it.id == "a-direct" })
        assertEquals(listOf("b-step", "a-direct"), store.forTaskRun("task", setOf("underlying")).map { it.id })
        assertEquals(listOf("b-step", "a-direct"), store.forSubject("conversation", "chat").map { it.id })
    }

    @Test fun restoredIndexWithSameSizeAndTimestampInvalidatesCachedRecords() {
        val file = File(context.filesDir, "workspace-artifacts.json").toPath()
        val replacement = file.resolveSibling("workspace-artifacts.restored-test")
        fun row(id: String) = """[{"id":"$id","path":"file.txt","runId":"run"}]"""
        Files.writeString(file, row("old"))
        val store = WorkspaceArtifactStore(context)
        assertEquals("old", store.list().single().id)
        Files.writeString(replacement, row("new"))
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file))
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        assertEquals(null, store.find("old"))
        assertEquals("new", store.find("new")?.id)
    }

    @Test fun corruptIndexCannotBeReplacedByAnOrdinaryRecordWrite() {
        val store = WorkspaceArtifactStore(context)
        store.record("run", "file.txt")
        assertEquals(1, store.list().size)
        val file = File(context.filesDir, "workspace-artifacts.json")
        val content = "[incomplete"
        file.writeText(content)
        val error = runCatching { store.record("run-2", "second.txt") }.exceptionOrNull()
        assertEquals("ARTIFACT_INDEX_INVALID", error?.message)
        assertEquals(content, file.readText())
    }

    @Test fun concurrentStoreInstancesDoNotLoseRecords() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..16).map { i -> Callable {
                WorkspaceArtifactStore(context).record("run", "$i.txt", id = "artifact-$i")
            } }
            val written = executor.invokeAll(jobs, 10, TimeUnit.SECONDS).map { it.get().id }.toSet()
            assertEquals(written, WorkspaceArtifactStore(context).list().map { it.id }.toSet())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun largeExistingFileIsRegisteredWithItsActualSize() {
        val root = io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage.workspace(context.filesDir)
        val file = File(root, "capacity-test/large.bin").apply { parentFile!!.mkdirs() }
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(1_073_741_825L) }
            val item = WorkspaceArtifactStore(context).record(
                "run", "capacity-test/large.bin", status = WorkspaceArtifact.STATUS_VERIFIED, sizeBytes = 1L,
            )
            assertEquals(file.length(), item.sizeBytes)
            assertEquals(file.length(), WorkspaceArtifactStore(context).find(item.id)?.sizeBytes)
        } finally {
            file.delete()
        }
    }
}
