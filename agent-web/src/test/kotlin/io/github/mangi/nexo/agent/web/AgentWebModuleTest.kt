package io.github.mangi.nexo.agent.web

import io.github.mangi.nexo.data.model.WebToolBackend
import io.github.mangi.nexo.data.model.WebToolsSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWebModuleTest {
    @Test
    fun htmlPageContentAndWebSettingsWorkCleanly() {
        val settings = WebToolsSettings()
        assertEquals(WebToolBackend.BUILTIN, settings.searchBackend)
        val extracted = HtmlPageContent.extract(
            html = "<html><head><title>Nexo</title></head><body><p>Hello world</p></body></html>",
            baseUrl = "https://example.com/",
            ensureActive = {},
        )
        assertEquals("Nexo", extracted.title)
        assertTrue(extracted.content.contains("Hello world"))
    }
}
