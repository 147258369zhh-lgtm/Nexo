package io.github.mangi.nexo.agent.browser

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserWindowListenerTest {
    @Test
    fun lateDestroyOfPreviousWindowDoesNotRemoveCurrentListener() {
        val bridge = BrowserFileTransferBridge()
        val events = mutableListOf<String>()
        val previous = bridge.observeUserDownloads { events += "previous" }
        val current = bridge.observeUserDownloads { events += "current" }
        previous.close()
        bridge.recordSavedFile(File("example.txt"), "https://example.org", "text/plain")
        assertEquals(listOf("current"), events)
        current.close()
        bridge.recordSavedFile(File("second.txt"), "https://example.org", "text/plain")
        assertEquals(listOf("current"), events)
    }
}
