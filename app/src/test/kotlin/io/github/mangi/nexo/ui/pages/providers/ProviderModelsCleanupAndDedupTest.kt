package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.isLocalModelServiceUrl
import io.github.mangi.nexo.application.model.modelChannelPrefix
import io.github.mangi.nexo.application.model.modelIdSubtitleText
import io.github.mangi.nexo.application.model.shouldShowModelIdSubtitle
import io.github.mangi.nexo.application.model.reliabilitySummary
import io.github.mangi.nexo.application.model.UnavailableModelRef
import io.github.mangi.nexo.application.model.collectUnavailableModels
import io.github.mangi.nexo.application.model.countStaleCandidates
import io.github.mangi.nexo.application.model.pruneUnavailableAndStaleCandidates
import io.github.mangi.nexo.application.model.unavailableProvidersSummary
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.ui.SettingsSearchTarget
import io.github.mangi.nexo.ui.defaultSettingsSearchEntries
import io.github.mangi.nexo.ui.filterSettingsSearchEntries
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsCleanupAndDedupTest {

    @Test
    fun shouldShowModelIdSubtitleHidesNormalizedDuplicatesAndShowsDistinctAliases() {
        assertFalse(shouldShowModelIdSubtitle("GLM-5.3", "auto/glm-5.3"))
        assertFalse(shouldShowModelIdSubtitle("DeepSeek V4.1 Flash", "auto/deepseek-v4.1-flash"))
        assertFalse(shouldShowModelIdSubtitle("deepseek-chat", "deepseek-chat"))
        assertFalse(shouldShowModelIdSubtitle("Gemini 2.5 Pro", "models/gemini-2.5-pro"))
        assertFalse(shouldShowModelIdSubtitle("Qwen_3.5", "auto/qwen-3.5"))
        assertFalse(shouldShowModelIdSubtitle("Custom", "   "))

        assertTrue(shouldShowModelIdSubtitle("主力编码", "claude-sonnet-4"))
        assertTrue(shouldShowModelIdSubtitle("极速问答", "auto/deepseek-v4.1-flash"))
        assertTrue(shouldShowModelIdSubtitle("GPT-4o", "openai/gpt-4o"))

        assertEquals("workbuddy", modelChannelPrefix("glm-5.3", "workbuddy/glm-5.3"))
        assertNull(modelIdSubtitleText("glm-5.3", "workbuddy/glm-5.3"))
        assertNull(modelChannelPrefix("GLM-5.3", "auto/glm-5.3"))
        assertEquals("claude-sonnet-4", modelIdSubtitleText("主力编码", "claude-sonnet-4"))
    }

    @Test
    fun formatContextPresetLabelFormatsCleanIntegersWithoutDecimals() {
        assertEquals("8K", formatContextPresetLabel(8_192))
        assertEquals("16K", formatContextPresetLabel(16_384))
        assertEquals("32K", formatContextPresetLabel(32_768))
        assertEquals("64K", formatContextPresetLabel(65_536))
        assertEquals("128K", formatContextPresetLabel(131_072))

        assertEquals("128K", formatContextPresetLabel(128_000))
        assertEquals("200K", formatContextPresetLabel(200_000))
        assertEquals("256K", formatContextPresetLabel(256_000))
        assertEquals("512K", formatContextPresetLabel(512_000))
        assertEquals("1M", formatContextPresetLabel(1_000_000))
        assertEquals("1M", formatContextPresetLabel(1_048_576))

        (contextWindowPresets + localContextWindowPresets).forEach { preset ->
            val label = formatContextPresetLabel(preset)
            assertFalse("Preset label must not contain decimal point: $label", label.contains('.'))
        }
    }

    @Test
    fun isLocalModelServiceUrlTreatsMagpieGatewayAsCloudAndLoopbackAsLocal() {
        assertFalse(isLocalModelServiceUrl("https://magpie.local/v1"))
        assertFalse(isLocalModelServiceUrl("http://magpie.local/v1"))
        assertFalse(isLocalModelServiceUrl("https://gateway.magpie.local/v1"))
        assertFalse(isLocalModelServiceUrl("https://api.openai.com/v1"))

        assertTrue(isLocalModelServiceUrl("http://127.0.0.1:11434/v1"))
        assertTrue(isLocalModelServiceUrl("http://localhost:1234/v1"))
        assertTrue(isLocalModelServiceUrl("http://192.168.1.8:8080/v1"))
        assertTrue(isLocalModelServiceUrl("http://eta-box.local/v1"))
    }

    @Test
    fun collectUnavailableModelsSelectsOnlyFailedMatchingWireIds() {
        val providerA = CustomProviderSetting(
            id = "p-magpie",
            name = "喜鹊网关",
            baseUrl = "https://magpie.local/v1",
            models = listOf(
                Model(id = "m-ok", modelId = "auto/glm-5.3", displayName = "GLM-5.3"),
                Model(id = "m-fail", modelId = "auto/broken-1", displayName = "Broken 1"),
                Model(id = "m-stale-wire", modelId = "auto/new-wire", displayName = "Renamed Wire"),
                Model(id = "m-unchecked", modelId = "auto/unchecked", displayName = "Unchecked"),
            ),
        )
        val providerB = CustomProviderSetting(
            id = "p-openai",
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            models = listOf(
                Model(id = "m-fail-2", modelId = "gpt-5-missing", displayName = "GPT-5 Missing"),
            ),
        )
        val now = 1_700_000_000_000L
        val health = mapOf(
            ModelHealthKey("p-magpie", "m-ok") to ModelHealthRecord("auto/glm-5.3", true, now, "ok"),
            ModelHealthKey("p-magpie", "m-fail") to ModelHealthRecord("auto/broken-1", false, now, "HTTP 404"),
            ModelHealthKey("p-magpie", "m-stale-wire") to ModelHealthRecord("auto/old-wire", false, now, "HTTP 404"),
            ModelHealthKey("p-openai", "m-fail-2") to ModelHealthRecord("gpt-5-missing", false, now, "HTTP 403"),
        )

        val unavailable = collectUnavailableModels(listOf(providerA, providerB), health)

        assertEquals(2, unavailable.size)
        assertEquals(listOf("p-magpie" to "m-fail", "p-openai" to "m-fail-2"), unavailable.map { it.providerId to it.modelId })
        assertEquals("喜鹊网关(1)、OpenAI(1)", unavailableProvidersSummary(unavailable))
    }

    @Test
    fun pruneUnavailableAndStaleCandidatesRemovesDeletedAndOrphanedBindings() {
        val provider = CustomProviderSetting(
            id = "p-1",
            name = "Magpie",
            baseUrl = "https://magpie.local/v1",
            models = listOf(
                Model(id = "m-keep", modelId = "auto/good", displayName = "Good"),
                Model(id = "m-del", modelId = "auto/bad", displayName = "Bad"),
            ),
        )
        val candidates = listOf(
            ModelCandidateBinding(providerId = "p-1", modelId = "m-keep"),
            ModelCandidateBinding(providerId = "p-1", modelId = "m-del"),
            ModelCandidateBinding(providerId = "deleted-provider-uuid", modelId = "deleted-model-uuid"),
            ModelCandidateBinding(providerId = "p-1", modelId = "missing-model-uuid"),
        )
        val removed = listOf(
            UnavailableModelRef("p-1", "Magpie", "m-del", "Bad", "auto/bad", "HTTP 404"),
        )

        assertEquals(2, countStaleCandidates(candidates, listOf(provider)))

        val pruned = pruneUnavailableAndStaleCandidates(candidates, listOf(provider), removed)
        assertEquals(listOf(ModelCandidateBinding(providerId = "p-1", modelId = "m-keep")), pruned)
    }

    @Test
    fun reliabilitySummaryReturnsNullWhenZeroSamplesAndFormatsNonZeroSamples() {
        val zeroStats = AgentCandidateReliabilityStats(
            providerId = "p1",
            modelId = "m1",
            sampleCount = 0,
            succeeded = 0,
            failed = 0,
            successRate = null,
            medianTotalMs = null,
            pricedSampleCount = 0,
            priceCoverage = null,
            costs = emptyList(),
            dataSufficient = false,
        )
        assertNull(zeroStats.reliabilitySummary())

        val activeStats = zeroStats.copy(
            sampleCount = 6,
            succeeded = 6,
            successRate = 1.0,
            medianTotalMs = 1_250L,
            dataSufficient = true,
        )
        val summary = activeStats.reliabilitySummary()
        assertNotNull(summary)
        assertTrue(summary!!.contains("30 天 6 次"))
        assertTrue(summary.contains("成功率 100%"))
    }

    @Test
    fun serviceCredentialsSearchEntryPointsToCapabilitySettingsGroup() {
        val matches = filterSettingsSearchEntries(defaultSettingsSearchEntries(), "服务账户")
        val entry = matches.firstOrNull {
            (it.target as? SettingsSearchTarget.Route)?.route == AppRoute.ServiceConnections()
        }
        assertNotNull("ServiceConnections must be searchable", entry)
        assertEquals("服务账户与凭据", entry!!.title)
        assertEquals("模型与语音 / 多模态与云工具", entry.group)
    }
}
