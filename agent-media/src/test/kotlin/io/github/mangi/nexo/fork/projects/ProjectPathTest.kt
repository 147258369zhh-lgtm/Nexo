package io.github.mangi.nexo.fork.projects

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectPathTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun guestResolutionRejectsSiblingNamesWithTheSamePrefix() {
        val root = temp.newFolder("work")
        val other = temp.newFolder("work-extra")
        assertNull(ProjectWorkspace.resolveGuestPath(File(other, "a"), root, "/workspace"))
        assertEquals("/workspace/a", ProjectWorkspace.resolveGuestPath(File(root, "a"), root, "/workspace"))
    }

    @Test fun storageRejectsIndirectPaths() {
        val root = temp.newFolder("work").canonicalFile
        val nested = File(root, "nested").apply { mkdir() }
        assertThrows(IllegalArgumentException::class.java) { ProjectWorkspace.projectDirectory(File(nested, ".."), "a") }
    }
}
