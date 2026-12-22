package io.github.mangi.nexo.ui.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectPreviewPatchTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun previewIncludesSmallNewTextOnlyAndLeavesTrackedPatchIntact() {
        folder.newFile("新文件.txt").writeText("one\ntwo\n")
        folder.newFile("binary").writeBytes(byteArrayOf(0, 1))
        val output = projectPreviewPatch("## main\n?? 新文件.txt\n?? binary\n M tracked", "tracked patch") {
            folder.root.resolve(it)
        }
        assertTrue(output.startsWith("tracked patch"))
        assertTrue(output.contains("+++ b/新文件.txt\n@@ -0,0 +1,2 @@\n+one\n+two"))
        assertFalse(output.contains("binary"))
    }
}
