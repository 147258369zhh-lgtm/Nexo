package io.github.mangi.nexo.agent.model

/** Runtime facts supplied by the Android host when composing platform capability guidance. */
data class PromptPlatformSummary(
    val linuxReady: Boolean? = null,
    val activeDevPortsCount: Int = 0,
    val installedMiniAppsCount: Int = 0,
    val mcpServersCount: Int = 0,
    val imageModelsSummary: List<String> = emptyList(),
    val videoModelsSummary: List<String> = emptyList(),
    val musicModelsSummary: List<String> = emptyList(),
    val mcpIndex: List<String> = emptyList(),
)
