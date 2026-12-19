package io.github.mangi.nexo.data.repository

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunArtifactCaptureAutoRegisterTest {

    @Test
    fun changedTerminalFilesDetectsNewlyCreatedFilesAcrossStandardAndDeliverableOnlyRoots() {
        val workspace = Files.createTempDirectory("nexo-ws-autoreg").toFile()
        val extraRoot = Files.createTempDirectory("nexo-extra-autoreg").toFile()
        try {
            val roots = listOf(
                RunArtifactCapture.TerminalScanRoot("android", workspace),
                RunArtifactCapture.TerminalScanRoot(
                    environment = "linux",
                    directory = extraRoot,
                    deliveryBasePath = "/tmp",
                    mirrorToWorkspace = true,
                    deliverableExtensionsOnly = true,
                ),
            )
            val before = RunArtifactCapture.snapshotTerminalRoots(roots)

            val wsFile = File(workspace, "output/report.md").apply {
                parentFile?.mkdirs()
                writeText("# Report\nhello")
            }
            val deliverableFile = File(extraRoot, "chart.png").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            // Non-deliverable temp scratch file in deliverableExtensionsOnly root should be ignored.
            File(extraRoot, "scratch.tmp").writeText("ignored")

            val changed = RunArtifactCapture.changedTerminalFiles(roots, before, limit = 24)
            val names = changed.map { it.getString("path") }.toSet()

            assertTrue("Expected workspace report.md in $names", "output/report.md" in names)
            assertTrue("Expected deliverable chart.png in $names", "chart.png" in names)
            assertEquals(2, changed.size)
            assertEquals(wsFile.length(), changed.first { it.getString("path") == "output/report.md" }.getLong("size_bytes"))
            assertEquals(deliverableFile.length(), changed.first { it.getString("path") == "chart.png" }.getLong("size_bytes"))
        } finally {
            workspace.deleteRecursively()
            extraRoot.deleteRecursively()
        }
    }
}
