package io.github.mangi.nexo.ui.components

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ComposerClipboardPasteAndStageTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun extractsPlainTextHtmlDataUrlImagesAndFilesWithoutLeakingContentUriText() {
        val plainClip = ClipData.newPlainText("note", "Hello Nexo")
        val plain = extractClipboardPastePayload(context, plainClip)
        assertEquals(listOf("Hello Nexo"), plain.textParts)
        assertTrue(plain.imageUris.isEmpty())
        assertTrue(plain.fileUris.isEmpty())
        assertFalse(plain.hasHtmlFallbackOnly)

        val htmlOnlyClip = ClipData(
            ClipDescription("html", arrayOf(ClipDescription.MIMETYPE_TEXT_HTML)),
            ClipData.Item("", "<b>Bold</b> &amp; <i>Italic</i>"),
        )
        val html = extractClipboardPastePayload(context, htmlOnlyClip)
        assertTrue(html.hasHtmlFallbackOnly)
        assertEquals("Bold & Italic", html.combinedText())

        val dataImageClip = ClipData.newPlainText("img", "data:image/png;base64,iVBORw0KGgo=")
        val dataImg = extractClipboardPastePayload(context, dataImageClip)
        assertEquals(listOf("data:image/png;base64,iVBORw0KGgo="), dataImg.imageUris)
        assertTrue(dataImg.textParts.isEmpty())

        val mixedClip = ClipData(
            ClipDescription("mixed", arrayOf("image/png", "application/pdf", ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(Uri.parse("content://example.provider/media/photo.png")),
        ).apply {
            addItem(ClipData.Item(Uri.parse("content://example.provider/docs/report.pdf")))
            addItem(ClipData.Item("请分析这两个附件"))
        }
        val mixed = extractClipboardPastePayload(context, mixedClip)
        assertEquals(listOf("content://example.provider/media/photo.png"), mixed.imageUris)
        assertEquals(listOf("content://example.provider/docs/report.pdf"), mixed.fileUris)
        assertEquals(listOf("请分析这两个附件"), mixed.textParts)
        assertTrue(mixed.combinedText().none { it == ':' })
    }

    @Test
    fun allTwentyEmptyStageArtworksProduceFiniteParticleModelsAndProjections() {
        assertEquals(20, NexoEmptyStageRotation.STAGE_COUNT)
        assertEquals(20, NexoParticleStageKind.entries.size)
        assertEquals(8, NexoParticleStageKind.entries.count { it.isExtendedArtwork })

        // Verify the 8 new artworks sit right at indices 1..8 after NEXO_CREST(0)
        assertEquals(NexoParticleStageKind.NEXO_CREST, NexoParticleStageKind.fromIndex(0))
        for (idx in 1..8) {
            assertTrue("Stage $idx should be one of the 8 new artworks", NexoParticleStageKind.fromIndex(idx).isExtendedArtwork)
        }

        for (kind in NexoParticleStageKind.entries) {
            val model = buildNexoParticleFieldModel(kind)
            assertTrue("${kind.name} must contain particles", model.count > 100)
            val sim = NexoParticleSimulation(model)
            sim.updateViewport(
                centerX = 540f,
                emblemCenterY = 900f,
                emblemRadius = 220f,
                wordmarkCenterY = 1220f,
                wordmarkHalfW = 210f,
                wordmarkHalfH = 36f,
            )
            sim.step(1f / 60f)
            for (i in 0 until model.count) {
                val angle = sim.timeSeconds * 1.65f
                val phase = model.phase[i] * 0.45f - (model.normX[i] * 0.78f + model.normY[i] * 0.62f) * 2.6f
                assertEquals(kotlin.math.sin(angle + phase),
                    kotlin.math.sin(angle) * sim.waveCos[i] + kotlin.math.cos(angle) * sim.waveSin[i], 0.00001f)
                assertTrue("${kind.name} posX[$i] finite", sim.posX[i].isFinite())
                assertTrue("${kind.name} posY[$i] finite", sim.posY[i].isFinite())
                assertTrue("${kind.name} posZ[$i] finite", sim.posZ[i].isFinite())
            }
        }
    }
}
