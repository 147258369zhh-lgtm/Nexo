package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFilePublisherTest {
    @get:Rule val temp = TemporaryFolder()

    private fun workspace() = TerminalPrivateStorage.workspace(temp.root).apply { mkdirs() }
    private fun publish(name: String = "item.txt", text: String = "new") =
        WorkspaceFilePublisher(temp.root).publishShared(name, text.toByteArray())

    @Test fun createsDirectoriesAndReplacesExistingRegularFile() {
        val first = publish(text = "first")
        assertEquals("first", first.readText())
        assertEquals(first, publish())
        assertEquals("new", first.readText())
        assertEquals("shared", first.parentFile!!.name)
    }

    @Test fun rejectsRelativeEscapeAndChildPaths() {
        for (name in listOf("../outside", "sub/file", ".", "..")) {
            assertThrows(IllegalArgumentException::class.java) { publish(name) }
        }
    }

    @Test fun replacingHardLinkDoesNotChangeOriginal() {
        val outside = temp.newFile("outside").apply { writeText("private") }
        val shared = File(workspace(), "shared").apply { mkdir() }
        Files.createLink(File(shared, "item.txt").toPath(), outside.toPath())
        assertEquals("new", publish().readText())
        assertEquals("private", outside.readText())
    }

    private fun link(name: File, target: File) {
        try {
            Files.createSymbolicLink(name.toPath(), target.toPath())
        } catch (e: IOException) {
            assumeNoException("Symbolic links unavailable", e)
        }
    }

    @Test fun rejectsLinkedParentBeforeWriting() {
        val outside = temp.newFolder("private")
        val original = File(outside, "item.txt").apply { writeText("private") }
        link(File(workspace(), "shared"), outside)
        assertThrows(IOException::class.java) { publish() }
        assertEquals("private", original.readText())
    }

    @Test fun rejectsLinkedFileBeforeWriting() {
        val original = temp.newFile("private").apply { writeText("private") }
        val shared = File(workspace(), "shared").apply { mkdir() }
        link(File(shared, "item.txt"), original)
        assertThrows(io.github.zhh_lgtm.nexo.workspace.files.FileToolException::class.java) { publish() }
        assertEquals("private", original.readText())
    }
}
