package io.github.mangi.nexo.agent.tool

import android.graphics.Bitmap
import android.graphics.Rect
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.device.ScreenCapturePolicy
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentScreenObservationContract
import io.github.mangi.nexo.agent.model.AgentToolProtocol.ModelImage
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScreenVisionTest {
    @Test
    fun resultClampsCoordinatesAndBoundsTextAndBlockCount() {
        val result = requireNotNull(ScreenVision.result(100, 80, listOf(
            ScreenVision.Block("  hello  ", -5, 4, 120, 90),
            ScreenVision.Block("outside", 110, 0, 120, 10),
        )))

        assertEquals("hello", result.getString("text"))
        assertEquals("screenshot", result.getString("coordinate_space"))
        assertEquals(100, result.getInt("width"))
        assertEquals(80, result.getInt("height"))
        val block = result.getJSONArray("blocks").getJSONObject(0)
        assertEquals(0, block.getInt("left"))
        assertEquals(100, block.getInt("right"))
        assertNull(ScreenVision.result(100, 80, listOf(ScreenVision.Block(" ", 0, 0, 1, 1))))
    }

    @Test
    fun renderMapsEligibleNodesToMarksAndExcludesPassword() {
        val image = image()
        val observation = observation(image, listOf(
            node(7, Rect(20, 10, 80, 40), clickable = true),
            node(8, Rect(40, 40, 90, 70), editable = true, password = true),
        ))

        val rendered = requireNotNull(ScreenVision.render(observation, mark = true, compress = false))

        assertEquals(1, rendered.marks.length())
        assertEquals("@e1", rendered.marks.getJSONObject(0).getString("label"))
        assertEquals(7, rendered.marks.getJSONObject(0).getInt("index"))
        assertEquals(200, rendered.image.width)
        assertEquals(100, rendered.image.height)
        assertTrue(rendered.image.bytes > 0)
    }

    @Test
    fun renderRejectsExternalOrMismatchedImages() {
        val original = image()
        val external = original.copy(source = "upload")
        val malformed = original.copy(width = 201)

        assertNull(ScreenVision.render(observation(external, emptyList()), mark = true, compress = false))
        assertNull(ScreenVision.render(observation(malformed, emptyList()), mark = true, compress = false))
        val untouched = requireNotNull(ScreenVision.render(observation(original, emptyList()), mark = false, compress = false))
        org.junit.Assert.assertSame(original, untouched.image)
        assertEquals(0, untouched.marks.length())
    }

    @Test
    fun prepareRetainsOriginalImageWhenRenderingCannotDecodeIt() = kotlinx.coroutines.runBlocking {
        val external = image().copy(source = "upload")
        val rejected = ScreenVision.prepare(observation(external, emptyList()), false,
            AgentScreenObservationContract.Options(true, true, 60))
        assertNull(rejected.ocr)
        assertNull(rejected.rendered)
        val broken = image().copy(reference = "data:image/png;base64,INVALID")
        val receipt = ScreenVision.prepare(
            observation(broken, emptyList()), true,
            AgentScreenObservationContract.Options(true, true, 60),
        )

        assertNull(receipt.ocr)
        org.junit.Assert.assertSame(broken, receipt.rendered?.image)
        assertEquals(0, receipt.rendered?.marks?.length())
    }

    @Test
    fun plannerStationaryObservationRefreshesCacheWithoutCountingFailedAction() {
        var now = 10L
        val planner = AgentObservationPlanner(cacheTtlMs = 100, clockMs = { now })
        planner.observe("same")
        planner.record("same", changed = false)
        planner.observe("same")
        planner.record("same", changed = false)
        assertTrue(planner.shouldBreakLoop())
        now += 99
        assertEquals(AgentObservationPlanner.Level.CACHED, planner.decide(false).level)
        planner.clear()
        assertFalse(planner.shouldBreakLoop())
        assertEquals(AgentObservationPlanner.Level.STRUCTURED, planner.decide(false).level)
    }

    @Test
    fun screenCapturePolicyFallsBackForEmptyOrUninformativeRequestedTree() {
        assertTrue(ScreenCapturePolicy.shouldCapture(false, true, false, emptyList()))
        assertTrue(ScreenCapturePolicy.shouldCapture(false, true, false, listOf(node(1, Rect(0, 0, 1, 1)))))
        assertFalse(ScreenCapturePolicy.shouldCapture(false, true, false, listOf(node(1, Rect(0, 0, 1, 1), text = "Ready"))))
        assertTrue(ScreenCapturePolicy.shouldCapture(false, false, true, emptyList()))
    }

    @Test
    fun observationOptionsEnableDependenciesForOcrAndMarks() {
        val ocr = AgentScreenObservationContract.resolve(org.json.JSONObject().put("offline_ocr", true))
        val marks = AgentScreenObservationContract.resolve(org.json.JSONObject().put("set_of_mark", true))

        assertTrue(ocr.offlineOcr)
        assertTrue(ocr.includeScreenshot)
        assertFalse(ocr.setOfMark)
        assertTrue(marks.setOfMark)
        assertTrue(marks.includeScreenshot)
        assertTrue(marks.includeUiTree)
    }

    private fun image(): ModelImage {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        return AgentImageCodec.fromScreenBytes(bytes, "screen", "image/png")
    }

    private fun observation(image: ModelImage, nodes: List<RootShellDeviceController.UiNode>) =
        RootShellDeviceController.Observation(
            "", image,
            RootShellDeviceController.ElementObservation("test", RootShellDeviceController.ElementSource.ACCESSIBILITY,
                "pkg", null, nodes, 60, false),
            RootShellDeviceController.CoordinateSpace(100, 50, 200, 100),
        )

    private fun node(
        index: Int,
        bounds: Rect,
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        text: String = "",
    ) = RootShellDeviceController.UiNode(index, text, "", "View", "pkg", "", bounds,
        clickable, false, false, false, editable, password, true, null)
}
