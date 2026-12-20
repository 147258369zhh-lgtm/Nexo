package io.github.mangi.nexo.ui.components

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CharacterImageCacheTest {
    @Suppress("DEPRECATION")
    @Test fun moderatePressureEvictsAndImageCanReload() = runBlocking {
        val file = File.createTempFile("character", ".png")
        try {
            file.outputStream().use { output ->
                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            assertNotNull(CharacterImageCache.load(file.path, 32))
            assertNotNull(CharacterImageCache.peek(file.path, 32))
            CharacterImageCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_MODERATE)
            assertNull(CharacterImageCache.peek(file.path, 32))
            assertNotNull(CharacterImageCache.load(file.path, 32))
        } finally {
            CharacterImageCache.clear()
            file.delete()
        }
    }
    @Suppress("DEPRECATION")
    @Test fun trimDuringDecodePreventsStaleCacheRepopulation() = runBlocking {
        val file = File.createTempFile("character-inflight", ".png")
        try {
            file.outputStream().use { output ->
                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            val decoded = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val load = async {
                CharacterImageCache.load(file.path, 32) {
                    decoded.complete(Unit)
                    resume.await()
                }
            }
            withTimeout(5_000) { decoded.await() }
            CharacterImageCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_MODERATE)
            resume.complete(Unit)
            assertNotNull(withTimeout(5_000) { load.await() })
            assertNull(CharacterImageCache.peek(file.path, 32))
            assertNotNull(CharacterImageCache.load(file.path, 32))
            assertNotNull(CharacterImageCache.peek(file.path, 32))
        } finally {
            CharacterImageCache.clear()
            file.delete()
        }
    }

}
