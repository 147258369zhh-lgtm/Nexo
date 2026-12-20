package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import java.io.File
import java.net.URI
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ArtifactLifecycleIntegrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val root get() = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile.apply { mkdirs() }
    private val ledger get() = NexoArtifactLedger(context)

    private fun deliver(path: String, chat: String = "chat"): Pair<File, String> {
        val source = File(root, path).apply { parentFile!!.mkdirs(); writeText("completed report $path") }
        val receipt = VerifiedFileDelivery.register(context, source,
            VerifiedFileDelivery.Owner("run", null, "conversation", chat), JSONObject().put("ok", true), false)
        assertTrue(receipt.toString(), receipt.getBoolean("delivery_verified"))
        return source to receipt.getString("artifact_id")
    }

    private fun readable(id: String) = File(URI(requireNotNull(NexoArtifactAccess(context).readableUri(id))))

    @Test fun deliveryIsQueryableReadableAndExplicitRemovalDeletesSnapshotOnly() {
        val (source, id) = deliver("user/report.txt")
        val subject = ledger.forSubject("conversation", "chat").single()
        assertEquals(subject, ledger.list(100).single { it.id == id })
        val snapshot = readable(id)
        assertEquals(source.readText(), snapshot.readText())
        assertTrue(ledger.remove(id))
        assertFalse(snapshot.exists())
        assertTrue(source.exists())
        assertNull(ledger.find(id))
        assertTrue(NexoArtifactLedger(context).forSubject("conversation", "chat").isEmpty())
        assertFalse(NexoArtifactLedger(context).list(100).any { it.id == id })
    }

    @Test fun conversationRemovalPreservesPinnedExportedInputSharedAndOtherConversation() {
        val (ordinarySource, ordinary) = deliver("user/ordinary.txt")
        val (_, pinned) = deliver("user/pinned.txt")
        val (_, exported) = deliver("user/exported.txt")
        val (_, other) = deliver("user/other.txt", "other")
        val ordinarySnapshot = readable(ordinary)
        val pinnedSnapshot = readable(pinned)
        val exportedSnapshot = readable(exported)
        assertTrue(ledger.setPinned(pinned, true))
        assertTrue(ledger.markExported(exported))
        val store = WorkspaceArtifactStore(context)
        val input = File(root, "user/input.txt").apply { writeText("user input") }
        store.record("import", "user/input.txt", kind = "input", id = "input", subjectType = "conversation", subjectId = "chat")
        val shared = File(root, "user/shared.txt").apply { writeText("shared") }
        store.record("run", "user/shared.txt", id = "shared-chat", subjectType = "conversation", subjectId = "chat")
        store.record("run", "user/shared.txt", id = "shared-other", subjectType = "conversation", subjectId = "other")
        ledger.removeConversation("chat")
        assertFalse(ordinarySnapshot.exists())
        assertTrue(ordinarySource.exists())
        assertTrue(pinnedSnapshot.exists())
        assertTrue(exportedSnapshot.exists())
        assertTrue(input.exists())
        assertTrue(shared.exists())
        assertNotNull(ledger.find(other))
        assertNotNull(ledger.find("shared-other"))
        assertNull(ledger.find(ordinary))
        assertEquals(setOf(pinned, exported), ledger.forSubject("conversation", "chat").map { it.id }.toSet())
    }

    @Test fun managedTerminalCloudDownloadAndPluginOutputsShareBothViews() {
        val outputs = RunArtifactDirectory(root, "run")
        val terminal = io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout.outputRelative("run")
        val managed = listOf("$terminal/result.md", "cloud/music.txt", "downloads/report.txt").map { path ->
            val relative = if (path.startsWith(terminal)) path else {
                val directory = outputs.prepare(path.substringBefore('/'))
                File(directory, path.substringAfter('/')).relativeTo(root).invariantSeparatorsPath
            }
            deliver(relative)
        }
        val plugin = File(context.filesDir, "plugin2/exports/test.nexusapp").apply {
            parentFile!!.mkdirs()
            writeText("user saved")
        }
        val scope = object : io.github.zhh_lgtm.nexo.run.RunExecutionScope() {
            override val executionIdentity = io.github.zhh_lgtm.nexo.kernel.api.RunRequest(
                io.github.zhh_lgtm.nexo.kernel.api.RunId("run"),
                io.github.zhh_lgtm.nexo.kernel.api.RunSource.CHAT,
                io.github.zhh_lgtm.nexo.kernel.api.RunMode.CHAT,
                io.github.zhh_lgtm.nexo.kernel.api.HostId("native-android"),
                io.github.zhh_lgtm.nexo.kernel.api.SessionId("chat"))
            override fun registerCancel(cancel: () -> Unit): AutoCloseable? = null
            override fun throwIfCancelled() = Unit
            override fun recordDeviceExecution(channel: io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel,
                stage: io.github.zhh_lgtm.nexo.run.DeviceExecutionStage) = Unit
        }
        val pluginId = scope.withSyncScope {
            CustomExportArtifacts.record(context, plugin.absolutePath, plugin.name, "plugin-export", "device",
                "application/zip", plugin.length())
        }
        val ids = managed.map { it.second }.toSet() + pluginId
        val subject = ledger.forSubject("conversation", "chat")
        assertEquals(ids, subject.map { it.id }.toSet())
        assertEquals(subject.toSet(), ledger.list(100).filter { it.id in ids }.toSet())
        val files = ids.associateWith(::readable)
        assertTrue(files.values.all { it.isFile && it.length() > 0 })
        ledger.removeConversation("chat")
        for ((source, id) in managed) {
            assertFalse(source.exists())
            assertFalse(files.getValue(id).exists())
            assertNull(ledger.find(id))
        }
        assertTrue(plugin.isFile)
        assertEquals(plugin, readable(pluginId))
    }

    @Test fun rejectsIntermediatesBeforeCreatingSnapshots() {
        for (name in listOf("build/generated/report.txt", "model.tmp", "out.class", "archive.partial")) {
            val source = File(root, name).apply { parentFile!!.mkdirs(); writeText("temp") }
            val result = VerifiedFileDelivery.register(context, source, VerifiedFileDelivery.Owner("run", null,
                "conversation", "chat"), JSONObject(), true)
            assertEquals("DELIVERY_INTERMEDIATE_FILE", result.getString("delivery_error"))
        }
        assertTrue(ledger.list().isEmpty())
        assertFalse(File(root, "artifacts/delivered").exists())
    }

    @Test fun movingThenDeletingSourceUpdatesLedgerAndRemovesSnapshot() {
        val (source, id) = deliver("user/moving.txt")
        val snapshot = readable(id)
        val moved = File(source.parentFile, "moved.txt")
        assertTrue(source.renameTo(moved))
        ledger.workspaceChanged(source, moved)
        assertEquals("user/moved.txt", WorkspaceArtifactStore(context).find(id)?.sourcePath)
        assertEquals(moved.readText(), readable(id).readText())
        assertTrue(moved.delete())
        ledger.workspaceChanged(moved)
        assertNull(ledger.find(id))
        assertFalse(snapshot.exists())
        assertFalse(NexoArtifactLedger(context).list(100).any { it.id == id })
    }
}
