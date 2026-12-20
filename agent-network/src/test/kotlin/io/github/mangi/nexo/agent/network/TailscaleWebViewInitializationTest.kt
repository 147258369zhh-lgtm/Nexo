package io.github.mangi.nexo.agent.network

import org.robolectric.RuntimeEnvironment

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TailscaleWebViewInitializationTest {
    @Test
    fun disabledStartupDefersWebViewProxyUntilFirstBrowserCreation() {
        val context = RuntimeEnvironment.getApplication()
        val settings = TailscaleSettingsStore(context)
        settings.update { it.copy(enabled = false) }
        val applied = mutableListOf<Pair<Int, Boolean>>()
        val manager = NexoGlobalTailscaleManager(
            context = context,
            settingsStore = settings,
            binaryProvider = { File(context.filesDir, "missing-tsnet") },
            systemTailnetIpDetector = { null },
            webViewProxyApplier = { port, enabled -> applied += port to enabled },
        )

        manager.startIfEnabled()
        assertEquals(emptyList<Pair<Int, Boolean>>(), applied)
        manager.applyCurrentWebViewProxy()
        assertEquals(listOf(0 to false), applied)
        manager.stop()
        assertEquals(1, applied.size)
    }
}
