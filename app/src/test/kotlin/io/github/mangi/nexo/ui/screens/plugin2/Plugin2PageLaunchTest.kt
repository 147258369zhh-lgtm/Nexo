package io.github.mangi.nexo.ui.screens.plugin2

import io.github.mangi.nexo.agent.plugin2.Plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.normalizeFileChooserMimeTypes
import io.github.mangi.nexo.agent.plugin2.Plugin2PageBridgePolicy

import android.app.Application
import android.webkit.ConsoleMessage
import io.github.mangi.nexo.agent.plugin2.Plugin2ManifestParser
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2PageLaunchTest {
    @Test fun pageEligibilityChangesWhenExactInstallationIsApproved() {
        val manifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"fixture.page","name":"Page","version":"1.0.0",
               "contributes":{"configPage":"index.html"}}""",
        )
        val pending = Plugin2Record(
            id = manifest.id, version = manifest.version, enabled = true, approved = false,
            sourceKind = "dev", sourcePath = "source", installDir = "install", installedAt = 0, updatedAt = 0,
            manifest = manifest,
        )
        assertEquals(Plugin2PageBlock.APPROVAL, plugin2PageBlock(pending, safeMode = false))
        val approved = pending.copy(approved = true)
        assertNull(plugin2PageBlock(approved, safeMode = false))
        assertEquals(Plugin2PageBlock.SAFE_MODE, plugin2PageBlock(approved, safeMode = true))
        assertEquals(Plugin2PageBlock.DISABLED, plugin2PageBlock(approved.copy(enabled = false), safeMode = false))
        assertEquals(Plugin2PageBlock.TRIPPED,
            plugin2PageBlock(approved.copy(enabled = false, trippedReason = "failed"), safeMode = false))
    }

    @Test fun webChromeCallbackForwardsConsoleLogAndUncaughtErrorFromCurrentView() {
        val policy = Plugin2PageBridgePolicy("fixture.page")
        val source = policy.pageUrl("assets/main.js") + "?query=sample"
        val logged = mutableListOf<Pair<String, String>>()
        var current = true
        val client = Plugin2LoggingWebChromeClient(policy, { current }) { level, message -> logged += level to message }

        assertTrue(client.onConsoleMessage(ConsoleMessage("hello", source, 12, ConsoleMessage.MessageLevel.LOG)))
        assertTrue(client.onConsoleMessage(ConsoleMessage("Uncaught Error: fixture", source, 13, ConsoleMessage.MessageLevel.ERROR)))
        current = false
        assertFalse(client.onConsoleMessage(ConsoleMessage("stale", source, 14, ConsoleMessage.MessageLevel.LOG)))
        assertEquals(listOf(
            "WEBVIEW_LOG" to "hello (assets/main.js:12)",
            "WEBVIEW_ERR" to "Uncaught Error: fixture (assets/main.js:13)",
        ), logged)
    }

    @Test fun fileChooserAcceptTypesNormalizeExtensionsAndWildcards() {
        assertEquals(listOf("*/*"), normalizeFileChooserMimeTypes(null).toList())
        assertEquals(listOf("*/*"), normalizeFileChooserMimeTypes(emptyArray()).toList())
        assertEquals(listOf("image/*"), normalizeFileChooserMimeTypes(arrayOf("image/*")).toList())
        assertEquals(
            listOf("image/png", "image/jpeg"),
            normalizeFileChooserMimeTypes(arrayOf(".png,.jpg")).toList(),
        )
        assertEquals(listOf("*/*"), normalizeFileChooserMimeTypes(arrayOf("image/*", "*/*")).toList())
    }
}
