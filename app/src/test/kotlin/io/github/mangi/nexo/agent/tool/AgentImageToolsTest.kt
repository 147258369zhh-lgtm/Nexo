package io.github.mangi.nexo.agent.tool

import android.app.Application
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.core.AndroidAgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentImageToolsTest {
    @Test
    fun invalidPathAndUnreadableLocalFileNeverInvokeRootOrLeaveAStagedImage() {
        val context = RuntimeEnvironment.getApplication()
        fun staged() = listOfNotNull(context.externalCacheDir, context.cacheDir)
            .flatMap { it.listFiles().orEmpty().toList() }
            .filter { it.name.startsWith("nexo-read-image-") }.toSet()
        val before = staged()
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { error("Unexpected root execution") }).use { root ->
            val tools = AgentImageTools(context, rootAvailable = { false }) { command, timeoutMs, maxBytes ->
                root.execute(command, timeoutMs, maxBytes).takeUnless { it.ok }?.exitCode
            }
            val denied = tools.readImage(JSONObject().put("path", "content:///bad"))
            assertTrue(denied.sensitive)
            assertEquals("IMAGE_PATH_DENIED", JSONObject(denied.content).getString("code"))
            val missing = tools.readImage(JSONObject().put("path", "/missing-${System.nanoTime()}.png"))
            assertTrue(missing.sensitive)
            assertTrue(missing.images.isEmpty())
            assertEquals("IMAGE_ACCESS_DENIED", JSONObject(missing.content).getString("code"))
        }
        assertEquals(before, staged())
    }
}
