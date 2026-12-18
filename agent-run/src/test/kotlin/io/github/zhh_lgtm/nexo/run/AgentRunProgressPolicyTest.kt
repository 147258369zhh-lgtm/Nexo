package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunProgressPolicyTest {
    private data class Run(val id: String, val quiet: Boolean)

    @Test
    fun visibleOwnerWinsThenFallsBackToFirstVisibleRun() {
        val runs = listOf(Run("quiet-owner", true), Run("other", false), Run("owner", false))

        assertEquals(Run("owner", false), AgentRunProgressPolicy.visibleRun(runs, "owner", Run::id, Run::quiet))
        assertEquals(Run("other", false), AgentRunProgressPolicy.visibleRun(runs, "missing", Run::id, Run::quiet))
        assertNull(AgentRunProgressPolicy.visibleRun(runs.take(1), "quiet-owner", Run::id, Run::quiet))
    }

    @Test
    fun ambientOverlayHidesOnlyQuietRunsWithoutPendingUserControl() {
        assertTrue(AgentRunProgressPolicy.hideAmbientOverlay(quiet = true, needsUserControl = false))
        assertFalse(AgentRunProgressPolicy.hideAmbientOverlay(quiet = true, needsUserControl = true))
        assertFalse(AgentRunProgressPolicy.hideAmbientOverlay(quiet = false, needsUserControl = false))
    }
}
