package io.github.mangi.nexo.agent.plugin2

/**
 * Decoupled hook bridging Plugin 2.0 `watchers` (`emitProposal = true`) to Proactive Muse's
 * `ProactiveProposalRepository` during Wave F2 serialized integration.
 */
fun interface Plugin2ProactiveProposalEmitter {
    fun emit(
        pluginId: String,
        watcherId: String,
        title: String,
        summary: String,
        urgency: String,
        actionPayloadJson: String,
        dedupKey: String,
    )
}

data class Plugin2WatcherSnapshot(
    val pluginId: String,
    val watcherId: String,
    val title: String,
    val lastRunAt: Long,
    val lastSuccessAt: Long = 0L,
    val lastSummary: String = "",
    val lastError: String? = null,
    val lastPayloadJson: String = "",
    val emittedProposal: Boolean = false,
) {
    val key: String get() = snapshotKey(pluginId, watcherId)
    companion object {
        fun snapshotKey(pluginId: String, watcherId: String): String = "$pluginId::$watcherId"
    }
}

data class Plugin2WatcherRunOutcome(
    val pluginId: String,
    val watcherId: String,
    val ok: Boolean,
    val skippedReason: String? = null,
    val summary: String = "",
    val error: String? = null,
    val proposalEmitted: Boolean = false,
    val durationMs: Long = 0L,
)
