package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelConfig

enum class SubagentConfigSource(val wireValue: String) {
    EXPLICIT("explicit"),
    PROFILE("profile"),
    GLOBAL("global"),
    CANDIDATE("candidate"),
    PRIMARY("primary"),
}

data class ResolvedSubagentConfig(
    val config: ModelConfig,
    val modelSource: SubagentConfigSource,
    val reasoningSource: SubagentConfigSource,
    val fallbackReason: String? = null,
    val toolsOverride: List<String>? = null,
    val disallowedTools: Set<String> = emptySet(),
    val maxToolCalls: Int? = null,
)
