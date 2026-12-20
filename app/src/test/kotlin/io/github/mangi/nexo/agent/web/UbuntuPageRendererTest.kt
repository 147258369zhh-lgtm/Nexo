package io.github.mangi.nexo.agent.web

import android.app.Application
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UbuntuPageRendererTest {
    private val cacheDir: File get() = RuntimeEnvironment.getApplication().cacheDir
    private val bundle = WebPageBundle("https://example.com/page", "<script src='/a.js'></script>", mapOf("https://example.com/a.js" to "document.title='ok'"))

    @Test
    fun mountsBundleAndRoutesOnlyAllowedRequestsThenCleansUp() = runBlocking {
        lateinit var mounted: File
        val runner = FakeRunner { request ->
            assertTrue(request.requireRootless)
            assertTrue(request.isolateFromHostStorage)
            assertTrue(request.restrictDirectNetwork)
            assertEquals(listOf("node", "/nexo-web-render/render.cjs"), request.command)
            mounted = File(request.extraReadOnlyMounts.keys.single())
            val data = JSONObject(File(mounted, "bundle.json").readText())
            assertEquals(bundle.url, data.getString("url"))
            assertEquals(bundle.html, data.getString("html"))
            assertEquals(bundle.scripts.values.single(), data.getJSONObject("scripts").getString(bundle.scripts.keys.single()))
            val script = File(mounted, "render.cjs").readText()
            assertTrue(script.contains("await context.route('**/*'"))
            assertTrue(script.contains("!mainServed && req.isNavigationRequest()"))
            assertTrue(script.contains("req.resourceType() === 'script'"))
            assertTrue(script.contains("await route.abort()"))
            assertTrue(script.contains("serviceWorkers: 'block'"))
            assertTrue(script.contains("routeWebSocket"))
            assertTrue(script.contains("RTCPeerConnection"))
            assertTrue(script.contains("connect-src 'none'"))
            UbuntuSubprocessResult(0, stdout = "<html>ok</html>")
        }
        assertEquals("<html>ok</html>", UbuntuPageRenderer(cacheDir, runner).render(bundle))
        assertFalse(mounted.exists())
    }

    @Test
    fun failedOrTruncatedExecutionReturnsNullAndCleansUp() = runBlocking {
        lateinit var mounted: File
        val runner = FakeRunner { request ->
            mounted = File(request.extraReadOnlyMounts.keys.single())
            UbuntuSubprocessResult(0, stdout = "partial", truncated = true)
        }
        assertNull(UbuntuPageRenderer(cacheDir, runner).render(bundle))
        assertFalse(mounted.exists())
    }

    @Test
    fun cancellationEscapesAndCleansUp() = runBlocking {
        lateinit var mounted: File
        val runner = FakeRunner { request ->
            mounted = File(request.extraReadOnlyMounts.keys.single())
            throw CancellationException("cancel")
        }
        try {
            UbuntuPageRenderer(cacheDir, runner).render(bundle)
            throw AssertionError("Expected cancellation")
        } catch (expected: CancellationException) {
            assertEquals("cancel", expected.message)
        }
        assertFalse(mounted.exists())
    }

    @Test
    fun runStopSignalEscapesAndCleansUp() = runBlocking {
        // Stateful control exceptions cannot be reflectively copied by coroutine stack recovery.
        class Stop(val runId: String) : RuntimeException(), RunStopSignal
        lateinit var mounted: File
        val stop = Stop("render-run")
        val runner = FakeRunner { request ->
            mounted = File(request.extraReadOnlyMounts.keys.single())
            throw stop
        }
        try {
            UbuntuPageRenderer(cacheDir, runner).render(bundle)
            throw AssertionError("Expected stop signal")
        } catch (expected: Stop) {
            assertTrue(expected === stop)
        }
        assertFalse(mounted.exists())
    }
    private class FakeRunner(private val execute: (UbuntuSubprocessRequest) -> UbuntuSubprocessResult) : UbuntuSubprocessRunner {
        override fun isAvailable(requireRootless: Boolean) = requireRootless
        override suspend fun run(request: UbuntuSubprocessRequest) = execute(request)
    }
}
