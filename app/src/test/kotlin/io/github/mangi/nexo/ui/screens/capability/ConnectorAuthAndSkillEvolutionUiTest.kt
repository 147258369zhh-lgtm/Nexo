package io.github.mangi.nexo.ui.screens.capability

import android.app.Application
import io.github.mangi.nexo.agent.skill.SkillEvolutionOverviewItem
import io.github.mangi.nexo.ui.screens.skills.filterEvolvedInstalledSkills
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConnectorAuthAndSkillEvolutionUiTest {
    @Test
    fun evolvedInstalledSkillsRemainVisibleOutsideRecipes() {
        val version = SkillImmutableVersion(
            skillId = "github-pdf-helper",
            version = 2,
            parentVersion = 1,
            title = "PDF Helper",
            description = "Desc",
            body = "Body",
            tools = emptyList(),
            contentSha256 = "a".repeat(64),
            triggerKind = SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION,
            evidenceRunId = "run-1",
            createdAtMs = 1_700_000_000_000L,
        )
        val tracked = listOf(
            SkillEvolutionOverviewItem("auto-recipe-1", "Recipe", "", "recipe", true, 1, 0, listOf(version.copy(skillId = "auto-recipe-1"))),
            SkillEvolutionOverviewItem("github-pdf-helper", "PDF Helper", "Desc", "user", true, 2, 0, listOf(version)),
            SkillEvolutionOverviewItem("untouched-skill", "Untouched", "", "user", true, 0, 0, emptyList()),
        )
        val filtered = filterEvolvedInstalledSkills(tracked, recipeIds = setOf("auto-recipe-1"))
        assertEquals(listOf("github-pdf-helper"), filtered.map { it.skillId })
    }
}
