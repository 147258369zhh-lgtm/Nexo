package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentHistoryPrivacyProjectionTest {
    @Test
    fun keepsCloudHistoryAndExplicitlyCloudTurnsAvailable() {
        val entries = listOf(
            entry("user-public", role = "user", local = false),
            entry("assistant-public", role = "assistant"),
            entry("user-next", role = "user", local = false),
        )

        assertEquals(emptySet<Int>(), AgentHistoryPrivacyProjection.localEntryIndexes(entries))
    }

    @Test
    fun retainsPrivateTurnAndFollowingNonUserEventsWithExistingStickyProjection() {
        val entries = listOf(
            entry("user-private", role = "user", local = true),
            entry("assistant-private", role = "assistant"),
            entry("user-public", role = "user", local = false),
            entry("assistant-after-private", role = "assistant"),
        )

        assertEquals(setOf(0, 1, 3), AgentHistoryPrivacyProjection.localEntryIndexes(entries))
    }

    @Test
    fun supplementAndContextSummaryKeepTheirOriginalTurnOwnership() {
        val supplement = listOf(
            entry("user-turn", role = "user"),
            entry("user-turn-supplement-1", role = "user", local = true),
            entry("assistant-turn", role = "assistant"),
            entry("user-next", role = "user", local = false),
        )
        val summary = listOf(
            entry("user-public", role = "user", local = false),
            entry("summary", role = "assistant", runId = "private-summary", local = null, summary = true),
            entry("assistant-after-summary", role = "assistant"),
        )

        assertEquals(setOf(0, 1, 2), AgentHistoryPrivacyProjection.localEntryIndexes(supplement))
        assertEquals(setOf(1, 2), AgentHistoryPrivacyProjection.localEntryIndexes(summary))
    }

    @Test
    fun legacyRestrictedUserAndRunIdsPropagateLocalityAcrossTheWholeTurn() {
        val entries = listOf(
            entry("legacy-user", role = "user"),
            entry("tool-result", role = "tool"),
            entry("run-user", role = "user", runId = "run-2", local = true),
            entry("run-assistant", role = "assistant", runId = "run-2"),
            entry("next-user", role = "user", runId = "run-3", local = false),
        )

        assertEquals(setOf(0, 1, 2, 3), AgentHistoryPrivacyProjection.localEntryIndexes(
            entries,
            legacyRestrictedUserIndexes = setOf(0),
        ))
    }

    private fun entry(
        id: String,
        role: String,
        runId: String = "",
        local: Boolean? = null,
        summary: Boolean = false,
    ) = AgentHistoryPrivacyEntry(
        messageId = id,
        historyRunId = runId,
        role = role,
        onDeviceOnly = local,
        contextSummary = summary,
    )
}
