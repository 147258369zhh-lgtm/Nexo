package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.browser.BrowserImage
import io.github.mangi.nexo.agent.browser.BrowserToolResult
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserToolExecutionTest {
    @Test
    fun mapsBrowserImagesAndForwardsCallIdentity() {
        val image = BrowserImage("data:image/png;base64,AA==", "image/png", 2, 1, 2)
        val context = RuntimeEnvironment.getApplication()
        val args = JSONObject().put("action", "get_page_info")
        var received: List<Any?> = emptyList()
        val handler = AgentBrowserToolHandler(
            context = context,
            enabled = { true },
            executeBrowser = { actualContext, actualArgs, runId, callId, _ ->
                received = listOf(actualContext, actualArgs, runId, callId)
                BrowserToolResult("{\"ok\":true}", listOf(image))
            },
            runId = "run-7",
            checkCancellation = {},
        )

        val result = handler.execute(args, "call-9")

        assertEquals(listOf(context, args, "run-7", "call-9"), received)
        assertEquals("{\"ok\":true}", result.content)
        val mapped = result.images.single()
        assertEquals(image.dataUrl, mapped.reference)
        assertEquals(image.mimeType, mapped.mimeType)
        assertEquals(image.bytes, mapped.bytes)
        assertEquals(image.width, mapped.width)
        assertEquals(image.height, mapped.height)
        assertEquals("agent_browser", mapped.source)
        assertTrue(mapped.preserveOriginal)
    }

    @Test
    fun disabledBrowserDoesNotInvokeSession() {
        val invoked = AtomicBoolean(false)
        val handler = AgentBrowserToolHandler(
            context = RuntimeEnvironment.getApplication(),
            enabled = { false },
            executeBrowser = { _, _, _, _, _ ->
                invoked.set(true)
                BrowserToolResult("unexpected")
            },
            runId = "run",
            checkCancellation = {},
        )

        val result = handler.execute(JSONObject(), "call")

        assertEquals("BROWSER_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
        assertFalse(invoked.get())
    }

    @Test
    fun cancellationCallbackIsPassedThroughAndCancellationPropagates() {
        val cancellation = AgentRunCancelledException()
        val handler = AgentBrowserToolHandler(
            context = RuntimeEnvironment.getApplication(),
            enabled = { true },
            executeBrowser = { _, _, _, _, check ->
                check()
                BrowserToolResult("unexpected")
            },
            runId = "run",
            checkCancellation = { throw cancellation },
        )

        val thrown = assertThrows(AgentRunCancelledException::class.java) {
            handler.execute(JSONObject(), "call")
        }

        assertSame(cancellation, thrown)
    }

    @Test
    fun normalizedTypeResolvesOtpAndSubsequentInspectionCannotPersistIt() {
        val bus = NexoArtifactBus(userWorkspaceProvider = { "unused" })
        val vault = OtpPlaceholderVault()
        val token = vault.mintPlaceholder("otp-test", "378459")
        val handler = AgentBrowserToolHandler(
            context = RuntimeEnvironment.getApplication(),
            enabled = { true },
            executeBrowser = { _, args, _, _, _, _ ->
                if (args.has("text")) assertEquals("378459", args.getString("text"))
                BrowserToolResult("""{"ok":true,"title":"secret 378459","url":"https://example.org/?otp=378459"}""")
            },
            runId = "otp-test",
            checkCancellation = {},
            otpVault = vault,
            artifactBus = bus,
        )
        handler.execute(JSONObject().put("action", " Type ").put("text", token), "type")
        val result = handler.execute(JSONObject().put("action", "inspect"), "inspect")
        assertFalse(result.content.contains("378459"))
        val tab = bus.list(io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter()).single()
        assertFalse(tab.label.contains("378459"))
        assertFalse(tab.uriOrPath.contains("378459"))
    }

    @Test
    fun previewLimitsReadSizeAndResolvesKnownTypes() {
        val root = org.junit.rules.TemporaryFolder().apply { create() }
        try {
            fun read(path: String) = WorkspaceLocalPreviewResolver.resolve(path, root.root, "", "", null)
            root.newFile("demo.mjs").writeText("export default 0")
            assertEquals("application/javascript", read("demo.mjs")?.mimeType)
            val big = root.newFile("video.mp4")
            java.io.RandomAccessFile(big, "rw").use { it.setLength(8L * 1024 * 1024 + 1) }
            org.junit.Assert.assertNull(read("video.mp4"))
            org.junit.Assert.assertNull(read("../demo.mjs"))
        } finally {
            root.delete()
        }
    }
}
