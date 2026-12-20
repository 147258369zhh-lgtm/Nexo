package io.github.mangi.nexo.agent.model

data class MagpieAccountEntry(
    val agent: String,
    val providerName: String = "",
    val user: String,
    val uid: String = "",
    val alias: String = "",
    val pin: String = "",
    val plan: String,
    val active: Boolean,
    val enabled: Boolean,
    val lapsed: String,
    val inFlight: Int = 0,
    val cooldownUntil: Long = 0L,
    val supportsCheckin: Boolean = false,
    val routingOrder: Int? = null,
    val routingSticky: Boolean = false,
    val routingStrategy: String = MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT,
) {
    val displayLabel: String
        get() = alias.ifBlank { user }.ifBlank { providerName.ifBlank { agent } }
}

data class MagpieRoutingConfig(
    val strategy: String = STRATEGY_LEAST_INFLIGHT,
    val stickySession: Boolean = true,
    val cooldownSec: Int = 45,
) {
    companion object {
        const val STRATEGY_LEAST_INFLIGHT = "least-inflight"
        const val STRATEGY_ROUND_ROBIN = "round-robin"
        const val STRATEGY_FILL_FIRST = "fill-first"
        const val STRATEGY_SMART = "smart"
        const val STRATEGY_PACE = "pace"
    }
}

data class MagpieCheckinSettings(
    val platforms: Map<String, Boolean>,
    val accounts: Map<String, Boolean>,
)

data class MagpieCheckinRecord(
    val agent: String,
    val providerName: String,
    val user: String,
    val uid: String,
    val alias: String,
    val pin: String,
    val day: String,
    val outcome: String,
    val credit: Double,
    val streak: Int,
    val message: String,
    val updatedAtMs: Long,
    val supported: Boolean,
) {
    val displayLabel: String
        get() = alias.ifBlank { user }.ifBlank { providerName.ifBlank { agent } }
}

data class MagpieCheckinSnapshot(
    val day: String,
    val records: List<MagpieCheckinRecord>,
)

data class MagpieSignInSessionState(
    val id: String,
    val agent: String,
    val url: String,
    val code: String,
    val state: String,
    val pasteCallback: Boolean,
    val user: String,
    val plan: String,
    val error: String,
)

data class MagpiePresetRegion(
    val id: String,
    val name: String,
    val chatUrl: String,
    val responsesUrl: String,
    val anthropicUrl: String,
)

data class MagpiePresetEntry(
    val id: String,
    val name: String,
    val shortName: String,
    val icon: String,
    val kind: String,
    val regionGroup: String,
    val note: String,
    val regionLabel: String,
    val noKey: Boolean,
    val website: String,
    val keysUrl: String,
    val regions: List<MagpiePresetRegion>,
)

data class MagpieProviderEntry(
    val id: String,
    val name: String,
    val preset: String,
    val region: String,
    val enabled: Boolean,
    val keyCount: Int,
    val keyPreview: String,
    val chatUrl: String,
    val responsesUrl: String,
    val anthropicUrl: String,
)
