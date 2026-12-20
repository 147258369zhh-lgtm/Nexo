package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoIconsTest {
    @Test fun allSymbolsHaveDrawablePathsAndKeepTheirDirectionality() {
        val getters = NexoIcons::class.java.methods.filter { it.returnType == ImageVector::class.java }
        assertTrue(getters.isNotEmpty())
        getters.forEach { method ->
            val icon = method.invoke(NexoIcons) as ImageVector
            assertSame(method.name, icon, method.invoke(NexoIcons))
            assertEquals(method.name, method.name.startsWith("getMirrored"), icon.autoMirror)
            assertTrue(method.name, icon.root.size > 0)
            for (path in icon.root) {
                assertTrue(method.name, path is VectorPath && path.pathData.isNotEmpty())
            }
        }
    }

    @Test fun semanticVariantsHaveDistinctVectorPaths() {
        val pairs = listOf(
            NexoIcons.Bookmark to NexoIcons.BookmarkBorder,
            NexoIcons.Warning to NexoIcons.ErrorOutline,
            NexoIcons.FolderOpen to NexoIcons.FolderShared,
            NexoIcons.FolderOpen to NexoIcons.Folder,
            NexoIcons.ChatBubble to NexoIcons.ChatBubbleOutline,
            NexoIcons.Delete to NexoIcons.DeleteOutline,
            NexoIcons.ContentPasteGo to NexoIcons.ContentPaste,
        )
        pairs.forEach { (first, second) ->
            val firstPaths = first.root.map { (it as VectorPath).pathData }
            val secondPaths = second.root.map { (it as VectorPath).pathData }
            assertNotEquals(firstPaths, secondPaths)
        }
    }

}
