package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.runtime.AgentEvent

/** A stopped/network-failed task is not evidence that a skill's steps are defective. */
object SkillRunQuality {
    private val attributableFailures = setOf("INVALID_ARGUMENT", "NOT_REGULAR_FILE")

    private val controlTools = SkillCoordination.controlTools() + NexoToolDiscoveryCatalog.NAMES +
        listOf("plan_manage", "goal_manage", "notepad_manage", "wait")

    fun outcome(
        completed: Boolean,
        interrupted: Boolean,
        events: List<AgentEvent>,
        preloaded: Boolean,
        declaredTools: Collection<String>,
    ): Boolean? {
        if (interrupted || declaredTools.isEmpty()) return null
        val pending = mutableMapOf<Pair<Int, String>, String>()
        val seen = mutableSetOf<Pair<Int, String>>()
        val work = mutableListOf<AgentEvent.ToolFinished>()
        var loadedRound: Int? = if (preloaded) 0 else null
        for (event in events) when (event) {
            is AgentEvent.ToolStarted -> {
                val key = event.round to event.toolCallId
                if (!seen.add(key)) return null
                pending[key] = event.name
            }
            is AgentEvent.ToolFinished -> {
                if (pending.remove(event.round to event.toolCallId) != event.name) return null
                if (event.effectUnknown || event.success == null) return null
                if (loadedRound == null && event.name == "skills_read" && event.success == true && event.confirmedForSkill) {
                    loadedRound = event.round
                }
                // Siblings in the read round were proposed before the model saw the body.
                if (loadedRound != null && event.round > loadedRound && substantive(event.name)) work += event
            }
            else -> Unit
        }
        if (pending.isNotEmpty() || work.isEmpty()) return null
        val last = work.last()
        if (!completed) return false.takeIf {
            last.name in declaredTools && last.success == false && last.failureCode in attributableFailures
        }
        return true.takeIf {
            work.any { it.name in declaredTools } && work.all { it.success == true && it.confirmedForSkill }
        }
    }

    private fun substantive(name: String) = name !in controlTools && !name.startsWith("skills_") &&
        !name.startsWith("memory_") && !name.startsWith("learning_")
}
