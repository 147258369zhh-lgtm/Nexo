package io.github.mangi.nexo.agent.cloud

import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudToolFilesTest {
    private class Control : CloudCallControl, ModelCallControl by SimpleModelCallControl() {
        override val cloudScopeKey = "test"
        override val cloudRunId = "run"
        override val cloudProjectId: String? = null
        override fun throwIfStopped() = throwIfCancelled()
    }

    @Test fun closedInputAtCancellationDoesNotPublishPartialBytes() {
        val control = Control()
        val source = CloudInputFile("document", "text/plain") {
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    control.cancel()
                    return -1
                }
            }
        }
        assertThrows(CancellationException::class.java) { source.readBounded(control, 1L) }
    }

    @Test fun declaredSizeCannotBypassTheActualInputLimit() {
        val source = CloudInputFile("document", "text/plain", 1L) { byteArrayOf(1, 2).inputStream() }
        val error = assertThrows(CloudApiException::class.java) { source.readBounded(Control(), 1L) }
        assertEquals("file_too_large", error.code)
    }

    @Test fun outputFailureRemainsPrivateAndCannotTriggerResubmission() {
        val failure = assertThrows(CloudApiException::class.java) {
            checkedPublication("music_result_save_failed") { throw IOException("private name") }
        }
        assertFalse(failure.toJson().getBoolean("retry_safe"))
        assertFalse(failure.toJson().toString().contains("private name"))
        val declined = assertThrows(CloudApiException::class.java) {
            checkedPublication("document_output_save_failed") { JSONObject().put("ok", false) }
        }
        assertTrue(declined.outcomeUnknown)
    }

    @Test fun cancelledPublicationMustNotBeConvertedToOutputFailure() {
        class Stop : IOException(), RunStopSignal
        assertThrows(Stop::class.java) { checkedPublication("output_save_failed") { throw Stop() } }
        assertThrows(CancellationException::class.java) {
            checkedPublication("output_save_failed") { throw CancellationException("stop") }
        }
    }

    @Test fun ambiguousMusicAccountCannotPickAnArbitraryKey() {
        val account = OpenAiCompatibleProviderSetting(
            id = "eleven", name = "Music", baseUrl = "https://api.elevenlabs.io/v1", apiKey = "fixture",
            models = listOf(Model("local-id", "music_v1", "Music")),
        )
        val selected = ImageModelBinding(account.id, "local-id")
        assertNotNull(OnlineMusicGeneration.bound(listOf(account), selected))
        assertNull(OnlineMusicGeneration.bound(listOf(account, account.copy(apiKey = "other")), selected))
    }

    @Test fun oldSettingsDecodeWithDefaultRoutesAndCredentialsStayRedacted() {
        val config = Json.decodeFromString<CloudToolsSettings>("""{"enabled":true}""")
        assertEquals("deepseek", config.routes.getValue("ocr").primary)
        assertEquals("bailian", config.routes.getValue("image_generate").primary)
        assertFalse(CloudToolsCredentials(deepSeekApiKey = "secret").toString().contains("secret"))
        val relay = RelayProviderCapabilities("one")
        assertEquals(relay, Json.decodeFromString<RelayProviderCapabilities>(Json.encodeToString(relay)))
    }
}
