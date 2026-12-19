package io.github.mangi.nexo.agent.runtime

import android.content.Context

/** Start recording only after the journal admits this checkpoint. */
suspend fun AgentRunCheckpointRecorder.Companion.create(
    context: Context,
    request: AgentRuntimeWire.RunRequest,
    nanoTime: () -> Long = System::nanoTime,
): AgentRunCheckpointRecorder? {
    val journal = RunJournal.get(context)
    if (!journal.startInFlight(request)) return null
    return AgentRunCheckpointRecorder(journal, request.runId, nanoTime)
}
