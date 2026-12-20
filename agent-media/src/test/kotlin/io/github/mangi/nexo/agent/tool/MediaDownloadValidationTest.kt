package io.github.mangi.nexo.agent.tool

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MediaDownloadValidationTest {
    @Test fun deniedUrlStopsBeforeNetworkAndFilePreparation() {
        val denied = IllegalArgumentException("blocked by host")
        val url = "file:///invalid"
        val failure = assertThrows(IllegalArgumentException::class.java) {
            MediaDownloadExecution.execute(
                RuntimeEnvironment.getApplication(),
                AgentToolProtocol.ToolCall("call", "download", "{}"),
                JSONObject().put("url", url),
                VerifiedFileDelivery.Owner("run", null, null, null),
                SimpleModelCallControl(),
            ) { requested ->
                assertEquals(url, requested)
                throw denied
            }
        }
        assertSame(denied, failure)
    }
}
