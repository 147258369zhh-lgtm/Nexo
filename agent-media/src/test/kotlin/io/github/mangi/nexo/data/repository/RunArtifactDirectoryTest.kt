package io.github.mangi.nexo.data.repository

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunArtifactDirectoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun runOutputsAreBoundToTheUnredirectedRunFolder() {
        val root = temp.newFolder("workspace")
        val own = RunArtifactDirectory(root, "first")
        val other = RunArtifactDirectory(root, "another")
        val file = File(own.prepare("cloud"), "result")
        assertTrue(own.contains(file))
        assertFalse(other.contains(file))
        assertFalse(own.contains(File(own.prepare("downloads"), "../../../private")))
        assertThrows(IllegalArgumentException::class.java) { own.prepare("../secret") }
    }

    @Test
    fun transportAndMirrorRetainRunKeysAndRejectUnsafePaths() {
        val root = temp.newFolder("capture").canonicalFile
        val run = File(root, "artifacts/run-1")
        org.junit.Assert.assertEquals(run, RunArtifactDirectory.prepareCapture(root, "run-1"))
        org.junit.Assert.assertEquals(File(run, "captured"), RunArtifactDirectory.prepareCapture(root, "run-1", mirror = true))
        assertThrows(IllegalArgumentException::class.java) {
            RunArtifactDirectory.prepareCapture(root, "../other")
        }
        val blocked = File(root, "artifacts/already-a-file").apply { writeText("unchanged") }
        assertThrows(IllegalStateException::class.java) {
            RunArtifactDirectory.prepareCapture(root, blocked.name)
        }
        org.junit.Assert.assertEquals("unchanged", blocked.readText())
    }

    @Test
    fun redirectedCaptureCannotCreateFilesInAnotherRunEvenWithinTheWorkspace() {
        val root = temp.newFolder("redirected").canonicalFile
        val foreign = RunArtifactDirectory.prepareCapture(root, "other")
        val redirected = File(foreign.parentFile, "first")
        try {
            Files.createSymbolicLink(redirected.toPath(), foreign.toPath())
        } catch (failure: java.nio.file.FileSystemException) {
            assumeNoException("the filesystem does not support symbolic links", failure)
        }
        try {
            assertThrows(IllegalStateException::class.java) { RunArtifactDirectory.prepareCapture(root, "first") }
            assertThrows(IllegalStateException::class.java) { RunArtifactDirectory.prepareCapture(root, "first", mirror = true) }
            assertTrue(foreign.listFiles()!!.isEmpty())
        } finally {
            Files.deleteIfExists(redirected.toPath())
        }
    }

    @Test
    fun redirectedRunCannotAdmitAnotherRunsFilesOrCreateCloudOutputs() {
        val root = temp.newFolder("workspace")
        val original = RunArtifactDirectory(root, "first")
        val other = RunArtifactDirectory(root, "other")
        val foreignFile = File(other.prepare("cloud"), "report").apply { writeText("private") }
        val target = original.prepare("downloads").parentFile!!
        assertTrue(target.listFiles()!!.single().delete())
        assertTrue(target.delete())
        try {
            Files.createSymbolicLink(target.toPath(), foreignFile.parentFile!!.parentFile!!.toPath())
        } catch (failure: java.nio.file.FileSystemException) {
            assumeNoException("the filesystem does not support symbolic links", failure)
        }
        assertFalse(original.contains(foreignFile))
        assertThrows(IllegalStateException::class.java) { original.prepare("cloud") }
    }
}
