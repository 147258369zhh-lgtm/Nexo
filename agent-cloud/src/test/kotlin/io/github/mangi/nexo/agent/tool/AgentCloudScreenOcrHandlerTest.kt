package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.cloud.CloudApiException
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCloudScreenOcrHandlerTest {
    private val call = AgentToolProtocol.ToolCall(
        id = "ocr-call-1",
        name = "cloud_document",
        argumentsJson = """{"operation":"ocr","request_id":"ocr-request-1","input_source":"current_screen","observation_id":"obs-1"}""",
    )
    private val args get() = JSONObject(call.argumentsJson)
    private val image = AgentToolProtocol.ModelImage(
        reference = "data:image/png;base64,AA==",
        mimeType = "image/png",
        bytes = 1,
        width = 1,
        height = 1,
        source = "screen",
    )

    @Test
    fun validatesThenAtomicallyConsumesSameObservationBeforeCloudCall() = runBlocking {
        val token = Any()
        val claimedTokens = mutableListOf<Any?>()
        val consuming = mutableListOf<Boolean>()
        var cloudImage: AgentToolProtocol.ModelImage? = null
        val handler = AgentCloudScreenOcrHandler(
            claimScreenshot = { _, expected, consume ->
                claimedTokens += expected
                consuming += consume
                AgentCloudScreenOcrHandler.ScreenshotClaim(token, image)
            },
            beforeUpload = { ToolExecutionDecision.Allow },
            isClosed = { false },
            isDisplayCurrent = { it === token },
            executeCloudDocumentOcr = { actualCall, actualArgs, actualImage ->
                assertSame(call, actualCall)
                assertEquals("ocr-request-1", actualArgs.getString("request_id"))
                cloudImage = actualImage
                AgentToolProtocol.ToolResult("{\"ok\":true}")
            },
        )

        val result = handler.execute(call, args)

        assertEquals("{\"ok\":true}", result.content)
        assertEquals(listOf(null, token), claimedTokens)
        assertEquals(listOf(false, true), consuming)
        assertSame(image, cloudImage)
    }

    @Test
    fun approvalRejectionStopsBeforeConsumingScreenshot() = runBlocking {
        var claimCalls = 0
        var cloudCalled = false
        val handler = AgentCloudScreenOcrHandler(
            claimScreenshot = { _, _, _ ->
                claimCalls++
                AgentCloudScreenOcrHandler.ScreenshotClaim(Any(), image)
            },
            beforeUpload = { ToolExecutionDecision.Reject("APPROVAL_REQUIRED", "确认后再识别") },
            isClosed = { false },
            isDisplayCurrent = { true },
            executeCloudDocumentOcr = { _, _, _ ->
                cloudCalled = true
                AgentToolProtocol.ToolResult("unexpected")
            },
        )

        val result = JSONObject(handler.execute(call, args).content)

        assertEquals("APPROVAL_REQUIRED", result.getString("code"))
        assertEquals(1, claimCalls)
        assertFalse(cloudCalled)
    }

    @Test
    fun cloudApiFailureIsMappedAndCancellationIsPropagated() = runBlocking {
        val apiFailure = CloudApiException("provider_unavailable", 503, outcomeUnknown = true)
        val apiHandler = handler { _, _, _ -> throw apiFailure }
        val apiToolResult = apiHandler.execute(call, args)
        val apiResult = JSONObject(apiToolResult.content)
        assertEquals("provider_unavailable", apiResult.getString("error"))
        assertEquals(true, apiResult.getBoolean("outcome_unknown"))
        assertTrue(apiToolResult.sensitive)

        val cancelled = AgentRunCancelledException()
        val cancelledHandler = handler { _, _, _ -> throw cancelled }
        assertSame(cancelled, assertThrows(AgentRunCancelledException::class.java) {
            runBlocking { cancelledHandler.execute(call, args) }
        })

        val coroutineCancellation = CancellationException("cancelled")
        val coroutineHandler = handler { _, _, _ -> throw coroutineCancellation }
        assertSame(coroutineCancellation, assertThrows(CancellationException::class.java) {
            runBlocking { coroutineHandler.execute(call, args) }
        })
    }

    @Test
    fun neverUploadsAReplacedObservationEvenWhenThePreviousDisplayIsCurrent() = runBlocking {
        val handler = AgentCloudScreenOcrHandler(
            claimScreenshot = { _, _, _ -> AgentCloudScreenOcrHandler.ScreenshotClaim(Any(), image) },
            beforeUpload = { ToolExecutionDecision.Allow },
            isClosed = { false },
            isDisplayCurrent = { true },
            executeCloudDocumentOcr = { _, _, _ -> error("the previous observation was replaced") },
        )
        assertEquals("NO_OBSERVATION", JSONObject(handler.execute(call, args).content).getString("code"))
    }

    @Test
    fun allRunStopSignalsEscapeTheCloudErrorMapping() {
        class Stop : RuntimeException(), io.github.zhh_lgtm.nexo.run.RunStopSignal
        val cancelled = Stop()
        val handler = handler { _, _, _ -> throw cancelled }
        assertSame(cancelled, assertThrows(Stop::class.java) { runBlocking { handler.execute(call, args) } })
    }

    @Test
    fun localRecognitionConsumesExactlyOnceAndNeverUploads() = runBlocking {
        val token = Any()
        val calls = mutableListOf<Boolean>()
        val handler = AgentCloudScreenOcrHandler(
            claimScreenshot = { _, expected, consume ->
                if (consume) assertSame(token, expected)
                calls += consume
                AgentCloudScreenOcrHandler.ScreenshotClaim(token, image)
            },
            recognizeOffline = { assertSame(image, it); JSONObject().put("text", "离线") },
            beforeUpload = { error("no upload approval needed") },
            isClosed = { false },
            isDisplayCurrent = { it === token },
            executeCloudDocumentOcr = { _, _, _ -> error("no cloud") },
        )
        val result = handler.execute(call, args)
        assertTrue(result.sensitive)
        assertEquals("离线", JSONObject(result.content).getString("text"))
        assertFalse(JSONObject(result.content).getBoolean("uploaded"))
        assertEquals(listOf(false, true), calls)
    }

    private fun handler(
        execute: (AgentToolProtocol.ToolCall, JSONObject, AgentToolProtocol.ModelImage) -> AgentToolProtocol.ToolResult,
    ) = AgentCloudScreenOcrHandler(
        claimScreenshot = { _, expected, consume ->
            AgentCloudScreenOcrHandler.ScreenshotClaim(expected ?: Any(), image)
                .also { assertTrue(!consume || it.image === image) }
        },
        beforeUpload = { ToolExecutionDecision.Allow },
        isClosed = { false },
        isDisplayCurrent = { true },
        executeCloudDocumentOcr = execute,
    )
}

