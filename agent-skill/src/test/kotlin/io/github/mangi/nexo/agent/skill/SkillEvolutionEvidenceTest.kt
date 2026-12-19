package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SkillEvolutionEvidenceTest {
    private val service = object : SkillEvolutionService<androidx.room.RoomDatabase>(
        database = { error("unexpected database") },
        daoFor = { error("unexpected query") },
        indexFor = { error("unexpected index") },
        loaderFor = { error("unexpected loader") },
        authoringFor = { error("unexpected install") },
        activeRuns = { 0 },
        runStartedAt = { _, _ -> null },
    ) {
        override val drafts = SkillDraftEngine(this)
        override fun enqueue(context: android.content.Context, immediate: Boolean) = error("unexpected enqueue")
        override fun cancelReviews(context: android.content.Context) = error("unexpected cancellation")
        override suspend fun <T> exclusive(block: suspend () -> T) = block()
    }

    private fun attempt(round: Int, tool: String, failure: String? = null, display: Int? = null) = listOf(
        AgentEvent.ToolStarted(round, "id-$tool", tool, ""),
        AgentEvent.ToolFinished(round, "id-$tool", tool, "", 0, 0, failure == null,
            failureCode = failure, verifiedGuiDisplay = display),
    )

    @Test
    fun recoveryRequiresMatchedReceiptsInALaterRound() {
        val failure = attempt(1, "read_file", "FILE_NOT_FOUND")
        val retry = attempt(2, "read_file")
        val ambiguous = listOf(
            failure + retry.last(), failure + retry.first() + retry, failure + attempt(1, "stat_file"),
            attempt(1, "tap_element", "STALE_CONTENT", 1) + attempt(2, "observe_screen") + attempt(3, "tap", display = 1),
            attempt(1, "tap_element", "STALE_CONTENT", 1) + attempt(2, "observe_screen", display = 1) + attempt(2, "tap", display = 1),
        )
        for (events in ambiguous) {
            assertEquals(SkillEvolutionTriggerKind.NONE, service.drafts.classifyTrigger(events).triggerKind)
        }
        assertEquals(SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR,
            service.drafts.classifyTrigger(failure + retry).triggerKind)
    }

    @Test
    fun emptyEvidenceDoesNotAuthorizeArbitraryToolClaims() {
        val source = SkillExperience("run", "global", "{}", "", 1)
        val recipe = SkillRecipe("example", "global", "示例技能", "既有技能演示", "body", "", updatedAt = 1)
        val patch = JSONObject("""{"reusable":true,"steps":[{"instruction":"未经验证的运行步骤","tools":["terminal"]}]}""")
        assertThrows(IllegalArgumentException::class.java) {
            service.installed.parseInstalledPatch(patch.toString(), recipe, source)
        }
    }
}
