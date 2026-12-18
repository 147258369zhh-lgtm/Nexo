package io.github.mangi.nexo.ui.screens.metrics

import io.github.mangi.nexo.data.model.CustomProviderSetting
import org.junit.Assert.*
import org.junit.Test

class AgentMetricsProjectionTest {
    @Test fun builtinLocalProvidersAreClassifiedAndDisplayedAsLocal() {
        val providers = listOf(
            "nexo-local-model-runtime-builtin" to "本地模型 · LiteRT-LM",
            "nexo-local-model-runtime-gguf" to "本地模型 · GGUF",
            "nexo-local-model-runtime-mnn" to "本地模型 · MNN",
        )
        providers.forEach { (id, label) ->
            assertTrue(isBuiltInLocalMetricProvider(id))
            assertEquals(label, metricProviderDisplayName(id, mapOf(id to "在线模型服务商")))
        }
        assertFalse(isBuiltInLocalMetricProvider("openai-compatible"))
        assertEquals("在线模型服务商", metricProviderDisplayName("openai-compatible", mapOf("openai-compatible" to "在线模型服务商")))
    }

    @Test fun allConfiguredStationsAreSelectableWithoutAnyRunHistory() {
        val stations = (1..6).map {
            CustomProviderSetting("station-$it", "Station", "https://station-$it.example/v1", apiKey = "test-only",
                sortOrder = it, isEnabled = it != 1)
        }
        val configured = configuredRelayStations(stations + stations.first().copy(id = "missing-key", apiKey = ""))
        assertEquals(listOf("station-2", "station-3", "station-4", "station-5", "station-6", "station-1"), configured.map { it.id })
    }

}
