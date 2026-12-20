package io.github.mangi.nexo.agent.network

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TailscaleDisabledStartupTest {
    @Test
    fun disabledStartupDoesNotLaunchExecutable() {
        val context = RuntimeEnvironment.getApplication()
        val directory = java.nio.file.Files.createTempDirectory("nexo-tsnet-disabled").toFile()
        var launches = 0
        val binary = File(directory, "tsnet").apply {
            writeText("test fixture")
            if (!canExecute()) assertTrue(setExecutable(true))
        }
        val settings = TailscaleSettingsStore(context).apply { update { it.copy(enabled = false) } }
        val manager = NexoGlobalTailscaleManager(
            context = context,
            settingsStore = settings,
            binaryProvider = { binary },
            stateDirProvider = { launches++; directory },
            systemTailnetIpDetector = { null },
            webViewProxyApplier = { _, _ -> },
        )
        try {
            manager.startIfEnabled()
            assertEquals(TailscaleConnectionState.STOPPED, manager.snapshot.value.state)
            assertEquals(0, launches)
            assertTrue(manager.snapshot.value.binaryAvailable)
        } finally {
            manager.stop()
            directory.deleteRecursively()
        }
    }
}
