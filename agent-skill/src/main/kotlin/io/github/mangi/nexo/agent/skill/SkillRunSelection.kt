package io.github.mangi.nexo.agent.skill

/** Keep the compatible index captured at start, then apply run-specific privacy and selection. */
class SkillRunSelection(installed: List<SkillIndexEntry>) {
    private val compatible = installed.filter { SkillCompatibilityChecker.evaluate(it).available }

    enum class Failure { INVALID_SELECTION, UNAVAILABLE, CONFLICT }

    class Selection internal constructor(val context: SkillContext, val coordination: SkillCoordinationPlan)

    suspend fun resolve(
        prompt: String,
        requestedIds: List<String>,
        visibleRecipe: suspend (String) -> Boolean,
        message: (Failure) -> String,
    ): Selection {
        val visible = compatible.filter { !it.id.startsWith("auto-") || visibleRecipe(it.id) }
        val selected = SelectedSkillResolver.resolve(visible, requestedIds)
        require(selected.error == null) {
            message(
                if (selected.error == "SELECTED_SKILL_SELECTION_INVALID") Failure.INVALID_SELECTION
                else Failure.UNAVAILABLE,
            )
        }
        val context = if (requestedIds.isEmpty()) SkillContext(installedSkills = visible) else SkillContext(
            installedSkills = selected.skills,
            selectedSkillIds = selected.skills.map { it.id },
        )
        val coordination = SkillCoordination.plan(
            context.installedSkills, prompt, explicitlySelectedIds = context.selectedSkillIds,
        )
        require(context.selectedSkillIds.isEmpty() || !coordination.requiresConfirmation) { message(Failure.CONFLICT) }
        return Selection(context, coordination)
    }
}
