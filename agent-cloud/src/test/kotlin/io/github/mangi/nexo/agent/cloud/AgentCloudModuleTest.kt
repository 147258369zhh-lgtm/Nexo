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
}
