package io.github.mangi.nexo.agent.cli

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CliWorkspacePathsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun guestAliasesAndLocalPathsResolveOnlyWorkspaceFiles() {
        val root = temp.newFolder("root")
        val file = File(root, "sample").apply { writeText("ok") }.canonicalFile
        val paths = CliWorkspacePaths({ root }, "/workspace", "/nexo-inputs")
        for (name in listOf("sample", "/workspace/sample", "/nexo-inputs/sample", file.absolutePath)) {
            assertEquals(file, paths.resolveExistingWorkspaceFile(name))
        }
        assertEquals("/workspace/sample", paths.toGuestPath(file))
        assertEquals("a_b.txt", cliShareFileName("a/b"))
        val sibling = temp.newFile("root-other")
        assertNull(paths.resolveWritableWorkspaceTarget("/workspace"))
        assertNull(paths.resolveWritableWorkspaceTarget("../root-other"))
        assertNull(paths.resolveExistingWorkspaceFile(sibling.absolutePath))
        assertNull(paths.toGuestPath(sibling))
    }
}
