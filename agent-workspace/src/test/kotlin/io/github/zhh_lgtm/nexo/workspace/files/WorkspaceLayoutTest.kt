package io.github.zhh_lgtm.nexo.workspace.files

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceLayoutTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun prefersIndependentDirectoryWithoutMovingLegacyData() {
        val files = temp.root
        val legacy = File(files, "terminal/workspace")
        val independent = File(files, "terminal-user/workspace")
        assertEquals(independent, WorkspaceLayout.workspace(files))
        legacy.mkdirs()
        val oldFile = File(legacy, "note").apply { writeText("old") }
        assertEquals(legacy, WorkspaceLayout.workspace(files))
        assertFalse(independent.exists())
        independent.mkdirs()
        assertEquals(independent, WorkspaceLayout.workspace(files))
        assertEquals("old", oldFile.readText())
    }
}
