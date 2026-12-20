package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.data.repository.ProviderModelStore
import io.github.mangi.nexo.data.repository.ProviderProbe
import io.github.mangi.nexo.data.repository.ProviderStore
import io.github.mangi.nexo.data.repository.RuntimeModelConfiguration
import io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Software Steward (软件管家) capabilities:
 * - Dynamic self-knowledge search & live app inspection (`nexo.guide.search`, `nexo.guide.inspect_app`)
 * - Controlled API provider onboarding, model fetching, health probing & default activation
 *   (`settings.provider.upsert_connection`, `settings.provider.fetch_models`, `settings.provider.probe_and_activate`)
 * - Controlled token pricing / free-tier / time-of-day schedule configuration (`settings.token_price.configure`)
 *
 * Strictly honors Option B approval policy and never exposes raw API keys in responses or audit logs.
 */
class StewardControls(
    private val registry: () -> NexoControlRegistry,
    private val providerStore: ProviderStore<*>,
    models: ProviderModelStore,
    probe: ProviderProbe<*>,
    private val activate: () -> NexoControlRegistration,
    private val runtime: RuntimeModelConfiguration<*>,
    private val localModelCount: () -> Int,
    private val metricCount: suspend (Context) -> Int,
    private val hasExecutable: (String) -> Boolean,
    private val wirelessStatus: (Context) -> WirelessStatus,
    private val rootGranted: () -> Boolean,
    private val accessibilityAvailable: (Context) -> Boolean,
    private val schedules: CustomPriceScheduleStore,
    private val prices: (Context) -> RunMetricsPrices,
) : NexoControlProvider {
    data class WirelessStatus(val paired: Boolean, val connected: Boolean)

    override val providerId: String = "steward_suite"
    private val connections = StewardProviderConnections(providerStore, models, probe)

    override fun capabilities(): List<NexoControlRegistration> = listOf(
        StewardGuideSearch.registration { query -> registry().search(query) },
        guideInspectRegistration(),
        connections.upsertProviderConnectionRegistration(),
        connections.fetchProviderModelsRegistration(),
        activate(),
        configureTokenPriceRegistration(schedules, prices),
    )

    private fun guideInspectRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "nexo.guide.inspect_app",
            title = "软件管家 · 应用全景状态体检",
            category = "软件管家",
            summary = "读取 Nexo 当前已配置服务商、激活默认模型、本地模型、权限状态、ADB/Linux 就绪度与计价覆盖（绝不暴露密钥）",
            danger = NexoControlDanger.SAFE,
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
            canRead = true,
        ),
        read = { context -> inspectAppSnapshot(context) },
        execute = { context, _ -> inspectAppSnapshot(context) },
    )

    private suspend fun inspectAppSnapshot(context: Context): JSONObject = withContext(Dispatchers.IO) {
        val providers = runCatching { providerStore.allProviders() }.getOrDefault(emptyList())
        val selectedProvider = runCatching { runtime.selectedProvider() }.getOrNull()
        val currentConfig = runCatching { runtime.currentRuntimeConfig() }.getOrNull()
        val localCount = runCatching { localModelCount() }.getOrDefault(0)
        val priceCount = runCatching { metricCount(context) }.getOrDefault(0)
        val adbReady = hasExecutable("libnexo_adb_exec.so")
        val prootReady = hasExecutable("libproot_exec.so")
        val wirelessAdb = runCatching { wirelessStatus(context) }.getOrNull()

        JSONObject()
            .put("activeProviderId", selectedProvider?.id ?: JSONObject.NULL)
            .put("activeProviderName", selectedProvider?.name ?: JSONObject.NULL)
            .put("activeModelId", currentConfig?.model ?: JSONObject.NULL)
            .put("totalProviders", providers.size)
            .put("enabledProviders", providers.count { it.isEnabled })
            .put(
                "providers",
                JSONArray().apply {
                    providers.filter { it.isEnabled || it.apiKey.isNotBlank() }.take(20).forEach { p ->
                        put(
                            JSONObject()
                                .put("id", p.id)
                                .put("name", p.name)
                                .put("enabled", p.isEnabled)
                                .put("hasApiKey", p.apiKey.isNotBlank())
                                .put("modelCount", p.models.count { it.isEnabled })
                                .put("host", runCatching { URI(p.baseUrl).host }.getOrNull() ?: ""),
                        )
                    }
                },
            )
            .put("localModelCount", localCount)
            .put("retainedRunMetricCount", priceCount)
            .put(
                "environment",
                JSONObject()
                    .put("rootGranted", rootGranted())
                    .put("accessibilityAvailable", runCatching { accessibilityAvailable(context) }.getOrDefault(false))
                    .put("wirelessAdbPaired", wirelessAdb?.paired == true)
                    .put("wirelessAdbConnected", wirelessAdb?.connected == true)
                    .put("integratedAdbBinaryReady", adbReady)
                    .put("linuxProotReady", prootReady),
            )
            .put("totalRegisteredCapabilities", registry().list().size)
    }
}
