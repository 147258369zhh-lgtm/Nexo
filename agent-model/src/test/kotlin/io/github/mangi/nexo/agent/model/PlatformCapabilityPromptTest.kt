package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformCapabilityPromptTest {
    @Test
    fun liveValuesAndMediaAvailabilityAreRenderedWithoutHostAccess() {
        val prompt = PlatformCapabilityPrompt.render(
            PromptPlatformSummary(
                linuxReady = true,
                activeDevPortsCount = 2,
                installedMiniAppsCount = 3,
                mcpServersCount = 1,
                imageModelsSummary = listOf("image/provider"),
                videoModelsSummary = listOf("video/provider"),
                musicModelsSummary = listOf("music/provider"),
            ),
        )
        assertTrue(prompt.contains("Linux=就绪"))
        assertTrue(prompt.contains("活跃开发端口=2"))
        assertTrue(prompt.contains("已装微应用=3"))
        assertTrue(prompt.contains("MCP=1"))
        assertTrue(prompt.contains("image/provider"))
        assertTrue(prompt.contains("video/provider"))
        assertTrue(prompt.contains("music/provider"))
        assertTrue(prompt.contains("Plugin 2.0"))

        val unavailable = PlatformCapabilityPrompt.render(PromptPlatformSummary(linuxReady = false))
        assertTrue(unavailable.contains("Linux=未安装"))
        assertFalse(unavailable.contains("已接入多模态创作模型"))
    }
}
