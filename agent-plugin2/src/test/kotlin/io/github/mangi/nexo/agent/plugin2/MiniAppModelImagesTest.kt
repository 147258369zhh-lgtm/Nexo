package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MiniAppModelImagesTest {
    @Test fun mixedCaseUriPrefixNormalizesWithoutChangingThePayload() {
        val params = JSONObject().put("image", "DATA:IMAGE/PNG;BASE64,QUJD")
        val image = MiniAppModelImages.parseModelImages(params).single()
        assertEquals("image/png", image.mimeType)
        assertEquals("data:image/png;base64,QUJD", image.reference)
        assertEquals(3, image.bytes)
    }

    @Test fun uriAndBatchLimitsApplyBeforeProcessingImages() {
        val overlong = "data:image/png;base64," + "a".repeat(4 * 1024 * 1024 + 1)
        assertThrows(IllegalArgumentException::class.java) {
            MiniAppModelImages.parseModelImages(JSONObject().put("image", overlong))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MiniAppModelImages.parseModelImages(JSONObject().put("images", JSONArray(List(7) { "data:image/png;base64,QUJD" })))
        }
    }
}
