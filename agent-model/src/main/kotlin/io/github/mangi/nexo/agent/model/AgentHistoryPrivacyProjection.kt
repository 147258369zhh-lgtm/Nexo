package io.github.mangi.nexo.agent.model

/** App-independent ownership metadata for one persisted or live conversation message. */
data class AgentHistoryPrivacyEntry(
    val messageId: String,
    val historyRunId: String,
    val role: String,
    val onDeviceOnly: Boolean?,
    val contextSummary: Boolean,
)

/** Projects turn-level locality constraints without depending on the app conversation model. */
object AgentHistoryPrivacyProjection {
    fun localEntryIndexes(
        entries: List<AgentHistoryPrivacyEntry>,
        legacyRestrictedUserIndexes: Set<Int> = emptySet(),
    ): Set<Int> {
        if (entries.isEmpty()) return emptySet()
        val owners = ArrayList<String>(entries.size)
        val restricted = mutableSetOf<String>()
        var owner = "legacy:prefix"
        var legacyStart: Int? = 0

        entries.forEachIndexed { index, entry ->
            if (entry.contextSummary) {
                val summaryOwner = entry.historyRunId.ifEmpty { "summary:$index" }
                owners += summaryOwner
                if (entry.onDeviceOnly != false) restricted += summaryOwner
                return@forEachIndexed
            }
            val supplement = entry.role == "user" && entry.messageId.startsWith("user-") &&
                entry.messageId.substringAfterLast("-supplement-", "").toIntOrNull() != null
            val previousOwner = owner
            owner = when {
                entry.historyRunId.isNotEmpty() -> entry.historyRunId
                supplement -> entry.messageId.removePrefix("user-").substringBeforeLast("-supplement-")
                entry.role == "user" -> entry.messageId.removePrefix("user-").ifEmpty { "legacy:$index" }
                else -> owner
            }
            if (entry.role == "user" && !supplement) {
                legacyStart = index.takeIf { entry.historyRunId.isEmpty() }
            } else if (legacyStart != null && owner != previousOwner) {
                // Older turns may only receive their durable run ID on a later supplement.
                for (prior in checkNotNull(legacyStart) until index) {
                    if (owners[prior] == previousOwner) owners[prior] = owner
                }
                if (previousOwner in restricted) restricted += owner
                legacyStart = null
            }
            owners += owner
            if (entry.onDeviceOnly == true ||
                (entry.onDeviceOnly == null && entry.role == "user" && index in legacyRestrictedUserIndexes)
            ) {
                restricted += owner
            }
        }

        if (restricted.isEmpty()) return emptySet()
        val localIndexes = mutableSetOf<Int>()
        var sawRestricted = false
        entries.forEachIndexed { index, entry ->
            val restrictedOwner = owners[index] in restricted
            if (restrictedOwner) sawRestricted = true
            if (restrictedOwner || (sawRestricted && entry.onDeviceOnly == null && entry.role != "user")) {
                localIndexes += index
            }
        }
        return localIndexes
    }
}
