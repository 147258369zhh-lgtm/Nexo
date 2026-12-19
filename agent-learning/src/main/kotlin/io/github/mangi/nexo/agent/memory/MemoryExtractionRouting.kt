package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.fork.learning.LearningKind
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier

data class ResolvedExtractionTarget(
    val scope: AgentMemoryScope,
    val layer: String,
    val tier: String,
    val domain: String,
    val isExperience: Boolean,
)

object MemoryExtractionRouting {
    /**
     * Resolves target scope/layer/tier/domain for an extraction decision.
     * Project-scoped memories resolve to bound project -> high-confidence name-inferred project ->
     * non-global `current` scope (or drop when only `global` is available) so they NEVER leak into `global`.
     */
    fun resolveDecisionTarget(
        decision: MemoryExtractionDecision,
        scopeKeys: List<String>,
        knownProjects: Map<String, String> = emptyMap(),
        contextText: String = "",
    ): ResolvedExtractionTarget? {
        val item = decision.item
        val kind = LearningKind.fromWire(item.kind) ?: LearningKind.FACT
        val isExp = MemoryAutomaticExtractor.isExperience(kind) ||
            item.layer == LayeredMemoryRouting.EXPERIENCE ||
            decision.domain.equals(MemoryDomain.EXPERIENCE.wire, ignoreCase = true)
        val wantsProject = item.scope == "project" ||
            item.scope.startsWith("project:") ||
            item.layer == "project" ||
            decision.domain.equals(MemoryDomain.PROJECT.wire, ignoreCase = true)

        if (wantsProject) {
            val boundKey = if (item.scope.startsWith("project:")) {
                // A specific project is never an alias for a different bound project.
                item.scope.takeIf { it in scopeKeys } ?: return null
            } else MemoryAutomaticExtractor.resolveScope("project", scopeKeys)
            val inferredProjectId = if (boundKey == null) {
                inferProjectIdByName("${item.topic}\n${item.content}", knownProjects)
            } else {
                null
            }
            val currentScope = MemoryAutomaticExtractor.resolveScope("current", scopeKeys)
                ?.let { runCatching { MemoryAutomationPolicy.parseScope(it) }.getOrNull() }
                ?.takeIf { it != AgentMemoryScope.GLOBAL }
            val targetScope = when {
                boundKey != null -> runCatching { MemoryAutomationPolicy.parseScope(boundKey) }.getOrNull()
                inferredProjectId != null -> AgentMemoryScope.fromPath("project", inferredProjectId)
                else -> currentScope
            } ?: return null
            val resolvedLayer = if (isExp) LayeredMemoryRouting.EXPERIENCE else "project"
            val resolvedDomain = if (isExp) MemoryDomain.EXPERIENCE.wire else MemoryDomain.PROJECT.wire
            val resolvedTier = decision.tier.ifBlank { MemoryTier.L2_SPECIALIZED.wire }
            return ResolvedExtractionTarget(targetScope, resolvedLayer, resolvedTier, resolvedDomain, isExp)
        }

        val resolvedLayer = when {
            isExp -> LayeredMemoryRouting.EXPERIENCE
            item.layer == LayeredMemoryRouting.EPISODIC ||
                decision.domain.equals(MemoryDomain.EVENT.wire, ignoreCase = true) -> LayeredMemoryRouting.EPISODIC
            else -> item.layer
        }
        val resolvedDomain = when {
            isExp -> MemoryDomain.EXPERIENCE.wire
            decision.domain.isNotBlank() -> decision.domain.lowercase()
            resolvedLayer == LayeredMemoryRouting.EPISODIC -> MemoryDomain.EVENT.wire
            else -> ""
        }
        val alias = MemoryAutomaticExtractor.resolveAutomaticScope(
            value = item.scope,
            keys = scopeKeys,
            evidence = item.evidence,
            layer = resolvedLayer,
            domain = resolvedDomain,
        ) ?: return null
        val targetScope = runCatching { MemoryAutomationPolicy.parseScope(alias) }.getOrNull() ?: return null
        val resolvedTier = when {
            decision.tier.isNotBlank() -> decision.tier
            resolvedLayer == LayeredMemoryRouting.EPISODIC -> MemoryTier.L3_EVENT.wire
            isExp -> MemoryTier.L2_SPECIALIZED.wire
            else -> ""
        }
        return ResolvedExtractionTarget(targetScope, resolvedLayer, resolvedTier, resolvedDomain, isExp)
    }

    fun inferProjectIdByName(text: String, knownProjects: Map<String, String>): String? {
        if (text.isBlank() || knownProjects.isEmpty()) return null
        val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        return knownProjects.entries
            .asSequence()
            .map { it.key to it.value.trim() }
            .filter { (_, name) -> name.isNotEmpty() }
            .sortedByDescending { it.second.length }
            .firstOrNull { (_, name) -> matchesProjectNameSafely(text, lines, name) }
            ?.first
    }

    private fun matchesProjectNameSafely(text: String, lines: List<String>, name: String): Boolean {
        if (lines.any { it.equals(name, ignoreCase = true) }) return true
        if (name.length < 3) return false
        val prefixBoundary = if (name.first().isAsciiWordChar()) "(?<![A-Za-z0-9_])" else ""
        val suffixBoundary = if (name.last().isAsciiWordChar()) "(?![A-Za-z0-9_])" else ""
        return Regex("$prefixBoundary${Regex.escape(name)}$suffixBoundary", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'
}
