package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GatewayDisplayNameNormalizationTest {
    @Test
    fun gatewayProviderRewritesAllLegacyChineseAndEnglishVariants() {
        val gatewayId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
        val gatewayMode = EmbeddedMagpieConnection.GATEWAY_MODE

        val legacyNames = listOf(
            "喜鹊网关",
            "喜鹊账号网关",
            "喜鹊多账号网关",
            "喜鹊多账号反代网关",
            "喜鹊网关 (Magpie)",
            "账号网关 (Magpie)",
            "账号网关（喜鹊）",
            "Magpie Gateway",
            "Magpie Multi-Account Gateway",
            "Magpie",
            "喜鹊",
            "   ",
            "",
        )

        legacyNames.forEach { legacy ->
            val normalized = normalizeGatewayDisplayName(gatewayId, gatewayMode, legacy)
            assertEquals("Failed for '$legacy'", DEFAULT_GATEWAY_DISPLAY_NAME, normalized)
            assertFalse(normalized.contains("喜鹊"))
            assertFalse(normalized.contains("magpie", ignoreCase = true))
        }
    }

    @Test
    fun gatewayProviderPreservesCustomNonLegacyName() {
        val normalized = normalizeGatewayDisplayName(
            id = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
            rawName = "我的主力聚合路由",
        )
        assertEquals("我的主力聚合路由", normalized)
    }

    @Test
    fun relayAndCustomProvidersStripLegacyBrandingCleanly() {
        assertEquals(
            "网关中转",
            normalizeGatewayDisplayName("custom-1", EmbeddedMagpieConnection.MODE, "喜鹊中转"),
        )
        assertEquals(
            "网关转接",
            normalizeGatewayDisplayName("custom-2", EmbeddedMagpieConnection.MODE, "Magpie Relay"),
        )
        assertEquals(
            "OpenAI",
            normalizeGatewayDisplayName("custom-3", "chat_completions", "OpenAI (Magpie)"),
        )
        assertEquals(
            "DeepSeek",
            normalizeGatewayDisplayName("deepseek", "chat_completions", "DeepSeek"),
        )
    }

    @Test
    fun maskGatewayDisplayUrlHidesMagpieLocalAndKeepsPublicUrls() {
        assertEquals(
            DEFAULT_LOCAL_GATEWAY_URL_LABEL,
            maskGatewayDisplayUrl(EmbeddedMagpieConnection.GATEWAY_DEFAULT_BASE_URL),
        )
        assertEquals(
            DEFAULT_LOCAL_GATEWAY_URL_LABEL,
            maskGatewayDisplayUrl("https://api.magpie.local/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1",
            maskGatewayDisplayUrl("https://api.openai.com/v1"),
        )
    }

    @Test
    fun sanitizeGatewayLabelRewritesLegacyTokensAndUrls() {
        val sanitized = sanitizeGatewayLabel("连接 https://magpie.local/v1 失败：Magpie 守护进程未响应（喜鹊）")
        assertFalse(sanitized.contains("magpie", ignoreCase = true))
        assertFalse(sanitized.contains("喜鹊"))
        assertEquals("连接 本地账号网关 失败：网关 守护进程未响应", sanitized)
    }
}
