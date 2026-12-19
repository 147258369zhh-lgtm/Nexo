package io.github.mangi.nexo.agent.plugin2

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36], application = android.app.Application::class)
class MiniAppMediaCapabilitiesTest {
    @Test fun boundsOnlyDecodeDoesNotRejectAValidPngAndTheOutputLimitIsHard() {
        val bitmap = android.graphics.Bitmap.createBitmap(32, 24, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val input = java.io.ByteArrayOutputStream()
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, input))
            var opens = 0
            val image = checkNotNull(MiniAppMediaCapabilities.decodeAndBoundImage({
                opens++
                input.toByteArray().inputStream()
            }))
            org.junit.Assert.assertEquals(2, opens)
            org.junit.Assert.assertEquals(32, image.width)
            org.junit.Assert.assertEquals(24, image.height)
            assertTrue(image.bytes in 1..MiniAppMediaCapabilities.MAX_IMAGE_BYTES)
            val failure = org.junit.Assert.assertThrows(Plugin2InvocationDenied::class.java) {
                MiniAppMediaCapabilities.encodeBitmapBounded(bitmap, maxOutputBytes = 1)
            }
            org.junit.Assert.assertEquals("PLUGIN2_IMAGE_TOO_LARGE", failure.code)
            assertFalse(bitmap.isRecycled)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun recentScreenshotCanFollowAnOldNewlyImportedScreenshot() {
        val media = MiniAppMediaCapabilities(org.robolectric.RuntimeEnvironment.getApplication())
        android.database.MatrixCursor(arrayOf("_id", "_display_name", "date_added", "datetaken")).use { cursor ->
            cursor.addRow(arrayOf<Any>(1L, "Screenshot_old.png", 30L, 10_000L))
            cursor.addRow(arrayOf<Any>(2L, "Screenshot_new.png", 26L, 25_000L))
            val match = media.selectScreenshot(cursor, 0, 20_000L)
            org.junit.Assert.assertEquals("Screenshot_new.png", match?.displayName)
        }
    }

    @Test
    fun screenshotRecognitionHandlesPathsAndNames() {
        assertTrue(MiniAppMediaCapabilities.isScreenshotMediaEntry("Pictures/Screenshots/", "", "image.png"))
        assertTrue(MiniAppMediaCapabilities.isScreenshotMediaEntry("", "截屏", "image.png"))
        assertTrue(MiniAppMediaCapabilities.isScreenshotMediaEntry("", "", "Screenshot_1.png"))
        assertFalse(MiniAppMediaCapabilities.isScreenshotMediaEntry("Pictures/Camera/", "Camera", "photo.jpg"))
    }
}
