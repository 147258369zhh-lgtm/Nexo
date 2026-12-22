package io.github.mangi.nexo.agent.cloud

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentCloudModuleTest {
    @Test
    fun cloudMediaProtocolBuildsImageRequest() {
        val req = CloudMediaProtocol.image(
            args = JSONObject().put("prompt", "A mountain sunrise"),
            model = "wan2.6-t2i",
            images = emptyList(),
            edit = false,
        )
        assertEquals("wan2.6-t2i", req.body.getString("model"))
    }
    @org.junit.Test
    fun mediaArgumentErrorsIncludeFieldsAndExample() {
        val speech = CloudMediaTools.validateArguments(org.json.JSONObject().put("operation", "speech_transcribe"))!!
        org.junit.Assert.assertTrue(speech.getString("message").contains("audio_path"))
        org.junit.Assert.assertEquals("speech_transcribe", speech.getJSONObject("example").getString("operation"))
        val image = CloudMediaTools.validateArguments(org.json.JSONObject().put("operation", "image_generate"))!!
        org.junit.Assert.assertTrue(image.getString("message").contains("prompt"))
        org.junit.Assert.assertEquals("image_generate", image.getJSONObject("example").getString("operation"))
        org.junit.Assert.assertNull(CloudMediaTools.validateArguments(org.json.JSONObject()
            .put("operation", "image_generate").put("prompt", "cat").put("request_id", "image-001")))
    }

}
