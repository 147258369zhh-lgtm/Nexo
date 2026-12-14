package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.CustomProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProviderConnectionHealthTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun catalogAndEachModelHaveIndependentEvidence() {
        val providerId = "test/relay"
        val first = Model(id = "id-a", modelId = "a", displayName = "A")
        val second = Model(id = "id-b", modelId = "b", displayName = "B")
        val firstKey = ModelHealthKey(providerId, first.id)
        val secondKey = ModelHealthKey(providerId, second.id)
        ProviderConnectionHealthStore.clear(context, providerId)

        ProviderConnectionHealthStore.recordCatalogSuccess(context, providerId)
        assertEquals(ProviderHealthState.CATALOG_AVAILABLE, ProviderConnectionHealthStore.records.value[providerId]?.state)
        assertNull(ProviderConnectionHealthStore.modelRecords.value[firstKey])
        ProviderConnectionHealthStore.recordModel(context, providerId, first, true, "基础文本已验证")
        ProviderConnectionHealthStore.recordModel(context, providerId, second, false, "检测失败")
        ProviderConnectionHealthStore.recordCatalogFailure(context, providerId)
        assertTrue(ProviderConnectionHealthStore.modelRecords.value.getValue(firstKey).verified)
        assertFalse(ProviderConnectionHealthStore.modelRecords.value.getValue(secondKey).verified)

        ProviderConnectionHealthStore.clearModel(context, providerId, first.id)
        assertNull(ProviderConnectionHealthStore.modelRecords.value[firstKey])
        assertEquals(ProviderHealthState.FAILED, ProviderConnectionHealthStore.records.value[providerId]?.state)
        ProviderConnectionHealthStore.clear(context, providerId)
        assertNull(ProviderConnectionHealthStore.modelRecords.value[secondKey])
        assertNull(ProviderConnectionHealthStore.records.value[providerId])
    }

    @Test
    fun healthDiagnosticDoesNotEchoUpstreamErrorText() {
        val error = AgentModelFailure("HTTP_401", false, "Bearer example-secret https://example.com?key=secret")
        assertEquals("鉴权失败（HTTP 401）", connectionHealthFailure(error))
        assertTrue(
            connectionHealthFailure(IllegalArgumentException("非本机模型服务必须使用 HTTPS"))
                .contains("允许此服务商使用 HTTP"),
        )
        assertTrue(
            connectionHealthFailure(AgentModelFailure("HTTP_302", false, "redirect"))
                .contains("重定向"),
        )
    }

    @Test
    fun batchTargetsOnlyEnabledRemoteTextModels() {
        val remote = CustomProviderSetting(
            id = "remote", name = "Remote", baseUrl = "https://api.example.test/v1", apiKey = "key",
            models = listOf(
                Model(id = "chat", modelId = "chat-model", displayName = "Chat"),
                Model(id = "disabled", modelId = "disabled-model", displayName = "Disabled", isEnabled = false),
                Model(id = "local-source", modelId = "local-model", displayName = "Local", source = ModelSource.LOCAL),
                Model(id = "image", modelId = "gpt-image-1", displayName = "Image"),
            ),
        )
        val localService = CustomProviderSetting(
            id = "local-service", name = "Local service", baseUrl = "http://127.0.0.1:11434/v1",
            models = listOf(Model(id = "loopback", modelId = "llama", displayName = "Loopback")),
        )
        val disabledProvider = remote.copy(id = "disabled-provider", isEnabled = false)

        val targets = providerModelProbeTargets(listOf(remote, localService, disabledProvider))

        assertEquals(listOf("remote" to "chat"), targets.map { it.provider.id to it.model.id })
    }
}
