package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.mangi.nexo.data.repository.UnresolvedUserInput
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Legacy records without an origin came from chat. Never reassign an unknown origin to chat. */
internal fun recoverySource(body: JSONObject): RunSource? {
    if (!body.has("recovery_surface") && !body.has("source")) return RunSource.CHAT
    val surface = if (body.has("recovery_surface")) body.opt("recovery_surface") as? String ?: return null else ""
    val name = surface.ifBlank { body.opt("source") as? String ?: return null }
    return RunSource.entries.firstOrNull { it.name == name }
}

internal inline fun <T> recoverRow(read: () -> T?): T? = try {
    read()
} catch (failure: Exception) {
    if (failure is CancellationException || failure is RunStopSignal || failure is InterruptedException) throw failure
    // A damaged revision cannot be used, but must not hide unrelated pending questions.
    android.util.Log.w("NexoRunInput", "Skipped unreadable recovery record: " + failure.javaClass.simpleName)
    null
}

internal class RecoveryMarkers(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun isConsumed(requestId: String): Boolean = preferences.contains(requestId)

    fun markConsumed(requestId: String, phase: RunInputPhase) {
        synchronized(preferences) {
            val values = preferences.all.entries
                .mapNotNull { (key, value) -> (value as? String)?.let { key to it } }
                .sortedBy { it.second.substringBefore(':').toLongOrNull() ?: 0L }
            val editor = preferences.edit().putString(requestId, "${System.currentTimeMillis()}:${phase.name}")
            values.take((values.size - MAX_RECOVERY_MARKERS + 1).coerceAtLeast(0)).forEach { (key, _) ->
                editor.remove(key)
            }
            check(editor.commit()) { "INPUT_RECOVERY_MARKER_UNAVAILABLE" }
        }
    }

    private companion object {
        const val PREFERENCES = "run_input_recovery"
        const val MAX_RECOVERY_MARKERS = 256
    }
}

internal data class RecoveredInputs(
    val questions: List<RunInputRequest>,
    val dispatch: List<Pair<RunInputRequest, String>>,
)

internal suspend fun readRecoveredInputs(
    appContext: Context,
    ledger: ExecutionLedger,
    openOutbox: (Context) -> RecoveredRunInputStore,
    additionalPending: (Context) -> List<RunInputRequest>,
): RecoveredInputs {
    val markers = RecoveryMarkers(appContext)
    val revisions = WorkflowRevisionStore(appContext)
    val pendingDispatch = mutableListOf<Pair<RunInputRequest, String>>()
    val restored = mutableListOf<RunInputRequest>()
    var cursor: UnresolvedUserInput? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val rows = ledger.unresolvedUserInputs(32, cursor)
        if (rows.isEmpty()) break
        restored += rows.mapNotNull { row ->
            currentCoroutineContext().ensureActive()
            if (row.runId.isBlank() || row.itemId.isBlank() || row.payloadRef.isBlank()) return@mapNotNull null
            recoverRow {
                val body = revisions.readCommitted("input", row.payloadRef)
                val requestId = body.optString("request_id").takeIf { it.isNotBlank() }
                    ?: return@recoverRow null
                if (body.optString("run_id") != row.runId) return@recoverRow null
                val (submitted, savedAnswer) = openOutbox(appContext).use { store ->
                    store.consumed(requestId) to store.pendingAnswer(appContext, requestId, row.runId)
                }
                if (savedAnswer == null && (submitted || markers.isConsumed(requestId))) return@recoverRow null
                val deadline = body.optLong("deadline_at", 0L)
                if (savedAnswer == null && deadline > 0L && System.currentTimeMillis() > deadline) {
                    markers.markConsumed(requestId, RunInputPhase.TIMED_OUT)
                    return@recoverRow null
                }
                val conversationId = body.optString("conversation_id").takeIf(String::isNotBlank)
                val question = body.optString("question").trim().takeIf { it.length in 1..2000 }
                    ?: return@recoverRow null
                val optionsJson = body.optJSONArray("options") ?: JSONArray()
                val options = (0 until optionsJson.length()).mapNotNull { index ->
                    optionsJson.optString(index).trim().takeIf { it.length in 1..200 }
                }
                val source = recoverySource(body) ?: return@recoverRow null
                val targetId = body.optString("target_id").takeIf(String::isNotBlank)
                if (source !in setOf(RunSource.CHAT, RunSource.GOAL, RunSource.MEETING_HOST, RunSource.MEETING_PARTICIPANT)) {
                    return@recoverRow null
                }
                if (source in setOf(RunSource.MEETING_HOST, RunSource.MEETING_PARTICIPANT) && targetId == null) {
                    return@recoverRow null
                }
                if (source in setOf(RunSource.CHAT, RunSource.GOAL) && conversationId == null) return@recoverRow null
                val request = RunInputRequest(
                    runId = row.runId,
                    source = source,
                    part = UserInputPart(requestId, requestId, question, options,
                        body.optBoolean("allow_free_text", true), RunInputForms.parse(body), deadline.takeIf { it > 0L }),
                    conversationId = conversationId,
                    targetId = targetId,
                    actorId = body.optString("actor_id").takeIf(String::isNotBlank),
                    recovered = true,
                    payloadRef = row.payloadRef,
                )
                if (savedAnswer == null) request else if (source in setOf(RunSource.CHAT, RunSource.GOAL)) {
                    pendingDispatch += request to savedAnswer
                    null
                } else null
            }
        }
        cursor = rows.last()
    }
    val knownIds = (restored.map { it.part.requestId } + pendingDispatch.map { it.first.part.requestId }).toMutableSet()
    val additional = openOutbox(appContext).use { outbox ->
        additionalPending(appContext).mapNotNull { request ->
            currentCoroutineContext().ensureActive()
            val id = request.part.requestId
            if (!knownIds.add(id)) return@mapNotNull null
            val saved = recoverRow { outbox.pendingAnswer(appContext, id, request.runId) }
            if (saved != null && request.source in setOf(RunSource.CHAT, RunSource.GOAL)) pendingDispatch += request to saved
            request.takeUnless { saved != null || outbox.consumed(id) || markers.isConsumed(id) }
        }
    }
    return RecoveredInputs((restored + additional).distinctBy { it.part.requestId }, pendingDispatch)
}
