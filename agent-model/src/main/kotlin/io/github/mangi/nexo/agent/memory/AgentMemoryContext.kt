package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.model.ConfirmedPromptUsage

/** Content-free provenance aligned by index with selectedEntries, before prompt budget pruning. */
data class SelectedMemoryTrace(
    val id: String, val scope: String, val layer: String?, val sourceKind: String, val version: String = "",
    val pinned: Boolean = layer == "core",
    val isBreeno: Boolean = false,
)

data class AgentMemoryContext(
    val enabled: Boolean,
    val revision: String,
    val byteSize: Int,
    val coreContent: String,
    val coreTruncated: Boolean,
    val headingIndex: String,
    val coreBudgetChars: Int,
    val supportingContent: String = "",
    val scopedContent: String = "",
    val reviewedContent: String = "",
    val learnedContent: String = "",
    val selectedEntries: List<String> = emptyList(),
    val sourceRevisions: Map<String, String> = emptyMap(),
    val selectedTrace: List<SelectedMemoryTrace> = emptyList(),
    val recordConfirmedUsage: ((String, ConfirmedPromptUsage) -> Unit)? = null,
    /** Omit the headings of entries already offered to the composed prompt. */
    val composedHeadingIndex: String? = null,
    val coreHasBreeno: Boolean = false,
    val headingHasBreeno: Boolean = false,
    val composedHeadingHasBreeno: Boolean = false,
) {
    companion object {
        val DISABLED = AgentMemoryContext(
            enabled = false,
            revision = "",
            byteSize = 0,
            coreContent = "",
            coreTruncated = false,
            headingIndex = "",
            coreBudgetChars = 0,
            supportingContent = "",
        )
    }
}


