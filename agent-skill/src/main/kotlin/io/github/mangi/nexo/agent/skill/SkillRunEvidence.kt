package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** One run's read receipts and bounded tool history. Evidence never grants access to a tool. */
class SkillRunEvidence(
    private val warn: (String) -> Unit = io.github.mangi.nexo.core.AndroidAgentLogger::warn,
) {
    private val used = ConcurrentHashMap.newKeySet<String>()
    private val history = mutableListOf<AgentEvent>()
    val events: List<AgentEvent> get() = history
    val usedIds: List<String> get() = used.toList()
    var truncated: Boolean = false
        private set
    @Volatile var evidenceTools: List<String> = emptyList()
        private set

    fun accept(event: AgentEvent) {
        if (event !is AgentEvent.ToolStarted && event !is AgentEvent.ToolFinished) return
        if (history.size >= 100) {
            truncated = true
            history.removeAt(0)
        }
        history.add(event)
    }

    suspend fun readResult(content: String, context: SkillContext, publishedTools: suspend (String) -> String?) {
        val id = runCatching { JSONObject(content) }.getOrNull()
            ?.takeIf { it.optBoolean("ok") }?.optString("id")?.takeIf(String::isNotBlank) ?: return
        used.add(id)
        val recipe = publishedTools(id)
        val declared = context.installedSkills.firstOrNull { it.id == id }?.declaration?.allowedTools.orEmpty()
        evidenceTools = (declared + recipe.orEmpty().lines()).filter(String::isNotBlank).distinct()
    }

    suspend fun recordUsage(
        request: AgentRuntimeWire.RunRequest,
        completed: Boolean,
        interrupted: () -> Boolean,
        recordLocal: (List<String>, Boolean?) -> Unit,
        recordEvolution: suspend (List<String>, Boolean?) -> Unit,
    ) {
        val preloaded = request.preloadedWorkflowSkill?.takeIf {
            request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE
        }
        val ids = (used + listOfNotNull(preloaded?.id)).toList()
        val successful = if (ids.size == 1 && !truncated) {
            SkillRunQuality.outcome(completed, interrupted(), events, preloaded != null, preloaded?.tools ?: evidenceTools)
        } else null
        runCatching { recordLocal(ids, successful) }.onFailure(::reportFailure)
        runCatching { recordEvolution(ids, successful) }.onFailure(::reportFailure)
    }

    private fun reportFailure(failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
            failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is Error
        ) throw failure
        warn("Skill usage record unavailable: ${failure.javaClass.simpleName}")
    }
}
