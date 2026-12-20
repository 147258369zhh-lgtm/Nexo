package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36], application = android.app.Application::class)
class WorkspaceFileDeliveryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writeHoldsDestinationLockUntilReceiptProcessingStarts() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val run = RunWorkspaceArtifacts(
            context, { null }, null, null, tmp.newFolder().absolutePath, { null },
            { error("no successful receipt") }, io.github.mangi.nexo.data.repository.RunArtifactCapture,
            io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges,
        )
        val locks = io.github.mangi.nexo.data.repository.VerifiedFileDelivery
        val delivery = WorkspaceFileDelivery(run, locks, { _, _, _ -> null }, { error("no delivery") })
        val args = org.json.JSONObject().put("destination", "dest/report.txt").put("path", "other")
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val entered = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        try {
            val call = io.github.mangi.nexo.agent.model.AgentToolProtocol.ToolCall("id", "move_file", args.toString())
            delivery.execute(call, args) {
                worker.execute {
                    entered.countDown()
                    locks.locked("report.txt") { released.countDown() }
                }
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertFalse(released.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                """{"ok":false}"""
            }
            assertTrue(released.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun duplicateRelativeNamesRequireAnExplicitMount() {
        val shared = tmp.newFolder("shared")
        val project = tmp.newFolder("project")
        val source = File(shared, "doc.txt").apply { writeText("source") }
        val result = File(project, "doc.txt").apply { writeText("result") }
        assertNull(resolveDeliverCandidate("doc.txt", "android", shared, project))
        assertEquals(source, resolveDeliverCandidate(WorkspaceLayout.LINUX_INPUTS_PATH + "/doc.txt", "linux", shared, project))
        assertEquals(result, resolveDeliverCandidate(WorkspaceLayout.LINUX_WORKSPACE_PATH + "/doc.txt", "linux", shared, project))
        assertEquals(result, resolveDeliverCandidate(result.absolutePath, "android", shared, project))
    }

    @Test fun sharedMountDoesNotConflictWithItself() {
        val root = tmp.newFolder()
        val source = File(root, "report").apply { writeText("one") }
        assertEquals(source, resolveDeliverCandidate("report", "linux", root, root))
    }
}
