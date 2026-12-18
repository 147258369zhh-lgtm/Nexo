package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChatWallpaperStorageTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, WALLPAPER_DIR).deleteRecursively()
        ShadowContentResolver.registerProviderInternal(AUTHORITY, WallpaperMimeProvider())
    }

    @After
    fun tearDown() {
        File(context.filesDir, WALLPAPER_DIR).deleteRecursively()
    }

    @Test
    fun importsFilesInfersKindsAndOnlyRemovesManagedWallpapers() = runBlocking {
        val directory = File(context.filesDir, WALLPAPER_DIR).apply { mkdirs() }
        val stale = File(directory, "chat_wallpaper_old.png").apply { writeBytes(byteArrayOf(1)) }
        val unrelated = File(directory, "keep.txt").apply { writeText("keep") }
        val staticUri = Uri.parse("content://$AUTHORITY/static")
        val staticBytes = byteArrayOf(9, 8, 7, 6)
        shadowOf(context.contentResolver).registerInputStream(staticUri, ByteArrayInputStream(staticBytes))

        val importedStatic = ChatWallpaperStorage.importFromUri(
            context,
            staticUri,
            expectedKind = "ANIMATED",
        ).getOrThrow()

        assertEquals("IMAGE", importedStatic.kind)
        assertTrue(importedStatic.uri.startsWith("file://"))
        assertTrue(importedStatic.file.name.endsWith(".png"))
        assertArrayEquals(staticBytes, importedStatic.file.readBytes())
        assertFalse(stale.exists())
        assertTrue(unrelated.exists())
        assertEquals(importedStatic.file.absolutePath, ChatWallpaperStorage.resolveLocalFile(importedStatic.uri)?.absolutePath)

        val animatedUri = Uri.parse("content://$AUTHORITY/animated")
        shadowOf(context.contentResolver).registerInputStream(animatedUri, ByteArrayInputStream(byteArrayOf(3, 2, 1)))
        val importedAnimated = ChatWallpaperStorage.importFromUri(context, animatedUri).getOrThrow()
        assertEquals("ANIMATED", importedAnimated.kind)
        assertTrue(importedAnimated.file.name.endsWith(".gif"))

        ChatWallpaperStorage.clearStoredWallpapers(context)
        assertFalse(importedAnimated.file.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun rejectsVideoEmptyAndOversizedInputsWithoutLeavingPartialFiles() = runBlocking {
        val videoUri = Uri.parse("content://$AUTHORITY/video")
        val video = ChatWallpaperStorage.importFromUri(context, videoUri)
        assertEquals(
            "不支持视频格式壁纸，请选择静态图片或动态 GIF/WebP",
            video.exceptionOrNull()?.message,
        )

        val emptyUri = Uri.parse("content://$AUTHORITY/empty.png")
        shadowOf(context.contentResolver).registerInputStream(emptyUri, ByteArrayInputStream(byteArrayOf()))
        val empty = ChatWallpaperStorage.importFromUri(context, emptyUri)
        assertEquals("所选壁纸文件为空", empty.exceptionOrNull()?.message)

        val oversizedUri = Uri.parse("content://$AUTHORITY/oversized.png")
        shadowOf(context.contentResolver).registerInputStream(
            oversizedUri,
            RepeatingInputStream(MAX_WALLPAPER_BYTES + 1),
        )
        val oversized = ChatWallpaperStorage.importFromUri(context, oversizedUri)
        assertEquals("壁纸文件过大（上限 24MB）", oversized.exceptionOrNull()?.message)
        assertTrue(File(context.filesDir, WALLPAPER_DIR).listFiles().isNullOrEmpty())
    }

    @Test
    fun resolvesOnlyExistingNonemptyLocalFiles() {
        val file = File(context.filesDir, WALLPAPER_DIR).apply { mkdirs() }
            .resolve("wallpaper.png")
            .apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertEquals(file.absolutePath, ChatWallpaperStorage.resolveLocalFile(file.absolutePath)?.absolutePath)
        assertEquals(file.absolutePath, ChatWallpaperStorage.resolveLocalFile(Uri.fromFile(file).toString())?.absolutePath)
        assertNull(ChatWallpaperStorage.resolveLocalFile(" "))
        assertNull(ChatWallpaperStorage.resolveLocalFile(File(file.parentFile, "empty.png").apply { createNewFile() }.path))
        assertNull(ChatWallpaperStorage.resolveLocalFile(File(file.parentFile, "missing.png").path))
    }

    private class WallpaperMimeProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String? = when (uri.lastPathSegment) {
            "static" -> "image/png"
            "animated" -> "image/gif"
            "video" -> "video/mp4"
            else -> null
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private class RepeatingInputStream(private var remaining: Int) : InputStream() {
        override fun read(): Int {
            if (remaining == 0) return -1
            remaining--
            return 0
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining == 0) return -1
            val count = minOf(length, remaining)
            buffer.fill(0, offset, offset + count)
            remaining -= count
            return count
        }
    }

    private companion object {
        const val AUTHORITY = "chat-wallpaper.test"
        const val WALLPAPER_DIR = "wallpapers"
        const val MAX_WALLPAPER_BYTES = 24 * 1024 * 1024
    }
}
