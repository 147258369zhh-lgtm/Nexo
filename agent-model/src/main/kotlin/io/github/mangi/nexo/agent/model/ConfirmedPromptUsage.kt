package io.github.mangi.nexo.agent.model

import org.json.JSONArray

/** Minimal provider-confirmed facts recorded by the memory usage ledger. */
data class ConfirmedPromptUsage(
    val model: String,
    val purpose: ProviderRequestPurpose,
    val embeddedLocalModel: Boolean,
    val hasCustomBody: Boolean,
    val messages: JSONArray,
)
