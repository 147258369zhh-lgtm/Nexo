package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject

/** Lazy model-facing capability directory backed by the existing tool schemas. */
class NexoCapabilityDirectory(
    private val tools: NativeToolDescriptors,
    private val custodian: () -> UnifiedSecretCustodian,
    private val registrations: (UnifiedSecretCustodian) -> List<UnifiedCapabilityRegistration>,
    private val captureAvailability: () -> (String) -> String?,
    private val cloud: CloudCapabilityCache,
) : CapabilityDirectory {
    private val schemas get() = tools.schemas
    private val descriptors get() = tools.byId
    private val active = linkedMapOf<String, CapabilityActivation>()

    override fun list(query: String): List<CapabilitySummary> =
        list(query, custodian())

    fun list(
        query: String,
        custodian: UnifiedSecretCustodian,
    ): List<CapabilitySummary> {
        val needle = query.trim()
        val unavailableCode = captureAvailability()
        // Resolve secrets at most once per listing, and only if a cloud tool matches the query.
        val cloudConfig by lazy { cloud.current() }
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
                        available = unavailableCode(descriptor.id) == null &&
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

    private fun unifiedRegistrations(
        query: String = "",
        custodian: UnifiedSecretCustodian,
    ): List<UnifiedCapabilityRegistration> {
        val needle = query.trim()
        return runCatching {
            registrations(custodian)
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
        val unavailable = captureAvailability()(descriptor.id)
        require(unavailable == null) { unavailable.orEmpty() }
        if (CloudToolAvailability.isCloudTool(toolId)) {
            require(cloud.current()?.let { CloudToolAvailability.isAvailable(toolId, it) } == true) {
                "CLOUD_TOOL_UNAVAILABLE"
            }
        }
        return CapabilityActivation(descriptor.id, descriptor.inputSchemaRef, expiresAt)
            .also { synchronized(active) { active[toolId] = it } }
    }

    fun schema(toolId: String): JSONObject? = schemas[toolId]?.let { JSONObject(it.toString()) }
}
