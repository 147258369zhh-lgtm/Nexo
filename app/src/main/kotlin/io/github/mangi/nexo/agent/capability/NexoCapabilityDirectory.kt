package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Lazy model-facing capability directory backed by the existing tool schemas. */
internal class NexoCapabilityDirectory private constructor(context: Context) : CapabilityDirectory {
    private val appContext = context.applicationContext
    /** 目录与恢复判定共用 [NexoToolDescriptors] 的同一份 descriptor，策略不会在两处漂移。 */
    private val schemas: Map<String, JSONObject> get() = NexoToolDescriptors.schemas
    private val descriptors: Map<String, ToolDescriptor> get() = NexoToolDescriptors.byId
    private val active = linkedMapOf<String, CapabilityActivation>()

    private data class CachedCloudConfig(
        val generation: Long,
        val providersSnapshot: List<io.github.mangi.nexo.data.model.ProviderSetting>?,
        val cachedAtNanos: Long,
        val config: CloudToolsRuntimeConfig,
    )

    @Volatile
    private var cachedCloudConfig: CachedCloudConfig? = null

    override fun list(query: String): List<CapabilitySummary> =
        list(query, appSecretCustodian(appContext))

    internal fun list(
        query: String,
        custodian: UnifiedSecretCustodian,
    ): List<CapabilitySummary> {
        val needle = query.trim()
        val capabilities = AgentToolCapabilities.capture(appContext)
        // Resolve secrets at most once per listing, and only if a cloud tool matches the query.
        val cloudConfig by lazy { currentCloudConfig() }
        val native = synchronized(active) {
            descriptors.values.asSequence()
                .filter { descriptor ->
                    needle.isEmpty() || listOf(descriptor.id, descriptor.namespace, descriptor.shortDescription)
                        .any { it.contains(needle, ignoreCase = true) }
                }
                .map { descriptor ->
                    CapabilitySummary(
                        id = descriptor.id,
                        namespace = descriptor.namespace,
                        description = descriptor.shortDescription,
                        effectClass = descriptor.effectClass,
                        available = capabilities.unavailableCode(descriptor.id) == null &&
                            (!CloudToolAvailability.isCloudTool(descriptor.id) ||
                                cloudConfig?.let { CloudToolAvailability.isAvailable(descriptor.id, it) } == true),
                        active = descriptor.id in active,
                    )
                }
                .toList()
        }
        val projected = projectBusSummaries(needle, custodian)
        return (native + projected)
            .distinctBy(CapabilitySummary::id)
            .sortedWith(compareBy(CapabilitySummary::namespace, CapabilitySummary::id))
    }

    internal fun unifiedRegistrations(
        query: String = "",
        custodian: UnifiedSecretCustodian = appSecretCustodian(appContext),
    ): List<UnifiedCapabilityRegistration> {
        val needle = query.trim()
        return runCatching {
            appCapabilityBus(appContext, custodian).registrations()
        }.getOrDefault(emptyList()).filter { reg ->
            needle.isEmpty() ||
                listOf(reg.registrationId, reg.displayName, reg.namespace, reg.kind.wireValue, reg.endpointSummary)
                    .any { it.contains(needle, ignoreCase = true) } ||
                reg.toolIds.any { it.contains(needle, ignoreCase = true) }
        }
    }

    private fun projectBusSummaries(
        needle: String,
        custodian: UnifiedSecretCustodian,
    ): List<CapabilitySummary> = unifiedRegistrations(query = "", custodian = custodian)
        .asSequence()
        .filter { it.kind != CapabilityBusKind.PLUGIN2 }
        .flatMap { reg ->
            if (reg.toolIds.isNotEmpty()) {
                reg.toolIds.asSequence().map { toolId ->
                    CapabilitySummary(
                        id = toolId,
                        namespace = reg.namespace,
                        description = "${reg.displayName} (${reg.kind.wireValue})",
                        effectClass = NexoToolEffectClassifier.classify(toolId),
                        available = reg.readyForDispatch,
                        active = false,
                    )
                }
            } else {
                sequenceOf(
                    CapabilitySummary(
                        id = reg.registrationId,
                        namespace = reg.namespace,
                        description = "${reg.displayName} (${reg.healthStatus})",
                        effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
                        available = reg.readyForDispatch,
                        active = false,
                    ),
                )
            }
        }
        .filter { summary ->
            needle.isEmpty() || listOf(summary.id, summary.namespace, summary.description)
                .any { it.contains(needle, ignoreCase = true) }
        }
        .toList()

    override fun describe(toolId: String): ToolDescriptor? = descriptors[toolId]

    override fun activate(toolId: String, expiresAt: Long): CapabilityActivation {
        val descriptor = descriptors[toolId] ?: error("Unknown capability: $toolId")
        require(expiresAt > 0) { "Activation expiry must be positive" }
        val unavailable = AgentToolCapabilities.capture(appContext).unavailableCode(descriptor.id)
        require(unavailable == null) { unavailable.orEmpty() }
        if (CloudToolAvailability.isCloudTool(toolId)) {
            require(currentCloudConfig()?.let { CloudToolAvailability.isAvailable(toolId, it) } == true) {
                "CLOUD_TOOL_UNAVAILABLE"
            }
        }
        return CapabilityActivation(descriptor.id, descriptor.inputSchemaRef, expiresAt)
            .also { synchronized(active) { active[toolId] = it } }
    }

    internal fun schema(toolId: String): JSONObject? = schemas[toolId]?.let { JSONObject(it.toString()) }

    internal fun invalidateCloudConfigCache() {
        cachedCloudConfig = null
    }

    internal fun currentCloudConfig(
        nowNanos: Long = System.nanoTime(),
        loader: () -> CloudToolsRuntimeConfig? = {
            runBlocking(Dispatchers.IO) { CloudToolsSettingsRepository.resolveRuntimeConfig(appContext) }
        },
    ): CloudToolsRuntimeConfig? {
        val generation = CloudToolsSettingsRepository.cacheGeneration()
        val providersSnapshot = io.github.mangi.nexo.data.repository.ProviderRepository.cachedProviders()
        cachedCloudConfig?.let { cached ->
            if (cached.generation == generation &&
                cached.providersSnapshot === providersSnapshot &&
                nowNanos - cached.cachedAtNanos in 0L until CLOUD_CONFIG_CACHE_TTL_NANOS
            ) {
                return cached.config
            }
        }
        return try {
            loader()?.also { resolved ->
                if (CloudToolsSettingsRepository.cacheGeneration() == generation) {
                    cachedCloudConfig = CachedCloudConfig(
                        generation = generation,
                        providersSnapshot = providersSnapshot,
                        cachedAtNanos = nowNanos,
                        config = resolved,
                    )
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val CLOUD_CONFIG_CACHE_TTL_NANOS = 3_000_000_000L

        @Volatile
        private var instance: NexoCapabilityDirectory? = null

        fun get(context: Context): NexoCapabilityDirectory = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.appContext === app } ?: NexoCapabilityDirectory(app).also { instance = it }
        }
    }
}
