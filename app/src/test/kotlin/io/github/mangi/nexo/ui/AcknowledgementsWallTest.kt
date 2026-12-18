package io.github.mangi.nexo.ui

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AcknowledgementsWallTest {
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun threeWholeNamesTraceTheLettersThenSettleBelowTheWord() {
        for (zoom in listOf(false, true)) {
            val colors = if (zoom) listOf(0xFF88EBDA, 0xFFA3C9FF, 0xFFE3BAFF)
                else listOf(0xFF007466, 0xFF285BC6, 0xFF6C37B2)
            val stamp = SignatureStamp(colors.map { androidx.compose.ui.graphics.Color(it.toInt()) }, zoom, zoom)
            val landmarks = if (zoom) listOf(73 to 90, 256 to 87, 112 to 235, 274 to 179)
                else listOf(36 to 65, 149 to 69, 241 to 69, 333 to 30)
            val height = if (zoom) 368 else 180
            val bitmap = android.graphics.Bitmap.createBitmap(800, height * 2, android.graphics.Bitmap.Config.ARGB_8888)
            val names = mutableListOf<String>()
            val boxes = mutableListOf<android.graphics.RectF>()
            val canvas = object : android.graphics.Canvas(bitmap) {
                override fun drawText(text: String, x: Float, y: Float, paint: android.graphics.Paint) {
                    names += text
                    boxes += android.graphics.RectF(x, y + paint.ascent(), x + paint.measureText(text), y + paint.descent())
                    super.drawText(text, x, y, paint)
                }
            }
            fun render(t: Float) {
                names.clear()
                boxes.clear()
                bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
                stamp.draw(canvas, bitmap.width.toFloat(), bitmap.height.toFloat(), t, 40f)
                assertEquals(wallNames, names)
                assertTrue(boxes.all { it.left >= 0 && it.top >= 0 && it.bottom <= height && it.right <= 400 })
                assertTrue("Overlapping names at $t", boxes.zipWithNext().none { (a, b) -> android.graphics.RectF.intersects(a, b) })
            }
            fun opaqueLetters() = landmarks.count { (x, y) -> android.graphics.Color.alpha(bitmap.getPixel(x * 2, y * 2)) > 200 }
            render(0f)
            val starting = boxes.toList()
            assertTrue(opaqueLetters() < 4)
            render(.42f)
            assertTrue(boxes.indices.all { boxes[it] != starting[it] })
            for (step in 1 until 25) render(step / 25f)
            render(1f)
            assertEquals(4, opaqueLetters())
            assertTrue(boxes.zipWithNext().all { (left, right) -> left.right < right.left })
            assertTrue(boxes.all { it.top > height - 53 })
            val output = java.io.File("build/reports/nexo-signatures-$zoom.png")
            output.parentFile!!.mkdirs()
            output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun namesAreOrderedAndAllOfflineNoticesCanBeOpened() {
        assertEquals(listOf("野草", "ca ca", "远方"), wallNames)
        assertEquals(4, wallCredits.size)
        val projects = wallCredits.values.flatten()
        assertEquals(projects.size, projects.distinctBy { it.name }.size)
        projects.forEach { entry ->
            assertTrue(entry.name, entry.asset != null || entry.repo.contains('/'))
            entry.asset?.let { file ->
                RuntimeEnvironment.getApplication().assets.open("licenses/$file").use { assertTrue(file, it.read() >= 0) }
            }
        }
    }
}
