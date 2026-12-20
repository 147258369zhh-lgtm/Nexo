package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.RuntimeModelPreferences
import io.github.mangi.nexo.agent.runtime.*
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome

/** Both input modes keep the runtime's model fallback, tools, approvals and handoff contract. */
internal fun runAssistantRequest(
    applicationContext: Context,
    runtimeClient: AgentRuntimeClient,
    runId: String,
    normalized: String,
    conversationKey: String,
    conversationHistory: List<ConversationMessage>,
    screen: NexoAssistantScreenContext.Snapshot,
    fromSpeech: Boolean,
    onEvent: (AgentEvent) -> Unit,
): AgentRuntimeWire.RunResult {
    val config = RuntimeModelPreferences.loadConfig()
    val payload = AgentExternalArchivePayload(userText = normalized, conversationKey = conversationKey, title = normalized.take(40))
    fun runVoiceRequest() = runtimeClient.run(
        request = AgentRuntimeWire.RunRequest(
            runId = runId, prompt = normalized,
            onDeviceOnly = RunProcessingConstraint.fromUserText(normalized),
            assistantScreenContext = screen.text,
            config = config.copy(supportsSearchSuggestions = true),
            images = listOfNotNull(screen.image), history = conversationHistory,
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "$conversationKey:$runId",
                source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
                payload = payload.toJson(),
                dismissEntrySurfaceOnForegroundOperation = true,
            ),
        ),
        onEvent = onEvent,
    )
    return if (!fromSpeech) runVoiceRequest() else {
        val timing = RuntimePhaseMetrics.Timer(applicationContext, RuntimePhase.VOICE_AGENT, runId)
        try {
            runVoiceRequest().also { timing.finish(if (it.ok) RuntimePhaseOutcome.SUCCESS else RuntimePhaseOutcome.FAILURE) }
        } catch (error: Exception) {
            timing.finish(RuntimePhaseMetrics.outcome(error)); throw error
        }
    }
}
