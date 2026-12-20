package io.github.mangi.nexo.fork.meeting

import org.json.JSONObject

internal data class MeetingHostAssignment(val participant: String, val instruction: String, val dependsOn: List<String> = emptyList())

internal class MeetingHostPlanningFailure(
    val code: String,
    message: String,
    val requestFailed: Boolean,
    cause: Throwable? = null,
) : Exception(message, cause)

internal data class MeetingHostAgentDraft(
    val profileName: String,
    val displayName: String,
    val summary: String,
    val providerId: String? = null,
    val modelId: String? = null,
    val modelReason: String? = null,
)

internal data class MeetingHostPlan(
    val assignments: List<MeetingHostAssignment> = emptyList(),
    val createAgents: List<MeetingHostAgentDraft> = emptyList(),
    val recruits: List<PlannedMeetingParticipant> = emptyList(),
    val solo: Boolean = false,
)

internal data class MeetingTarget(
    val participant: MeetingParticipantEntity,
    val instruction: String,
    val dependsOn: List<String> = emptyList(),
)
internal data class MeetingPlannedDispatch(val targets: List<MeetingTarget>, val recruits: List<PlannedMeetingParticipant> = emptyList(), val solo: Boolean = false)

/** Accept only an exact profile or its mention spelling; never guess from a display name. */
internal fun resolvePlannedProfile(raw: String, available: Collection<String>): String? {
    val name = raw.trim()
    return MeetingMentionRouter.resolveProfile(name, available)
        ?: available.firstOrNull { MeetingMentionRouter.formatMention(it) == name }
        ?: available.filter { MeetingMentionRouter.formatMention(it).equals(name, ignoreCase = true) }.singleOrNull()
}

internal fun parseHostPlan(raw: String, recruitLimit: Int): MeetingHostPlan {
    require(recruitLimit in 0..8)
    val root = extractPlanJson(raw) ?: return MeetingHostPlan()
    val rawTasks = root.optJSONArray("tasks") ?: return MeetingHostPlan()
    if (root.optString("mode") == "solo" && rawTasks.length() == 0 &&
        (!root.has("create_agents") || root.optJSONArray("create_agents")?.length() == 0)) return MeetingHostPlan(solo = true)
    if (root.optString("mode") == "solo" || rawTasks.length() !in 1..8) return MeetingHostPlan()
    if (root.has("create_agents")) {
        val agents = root.optJSONArray("create_agents") ?: return MeetingHostPlan()
        if (agents.length() > recruitLimit) return MeetingHostPlan()
        val names = mutableSetOf<String>()
        for (index in 0 until agents.length()) {
            val agent = agents.optJSONObject(index) ?: return MeetingHostPlan()
            val name = (agent.opt("profile_name") as? String)?.trim()?.lowercase() ?: return MeetingHostPlan()
            if (!Regex("[a-z0-9][a-z0-9_-]{1,47}").matches(name) || !names.add(name) ||
                (agent.opt("summary") as? String).isNullOrBlank()) return MeetingHostPlan()
        }
    }
    for (index in 0 until rawTasks.length()) {
        val item = rawTasks.optJSONObject(index) ?: return MeetingHostPlan()
        if ((item.opt("participant") as? String).isNullOrBlank() ||
            (item.opt("instruction") as? String).isNullOrBlank()) return MeetingHostPlan()
        if (item.has("depends_on")) {
            val dependencies = item.optJSONArray("depends_on") ?: return MeetingHostPlan()
            if (dependencies.length() > 8 || (0 until dependencies.length()).any {
                dependencies.opt(it) !is String || dependencies.optString(it).isBlank()
            }) return MeetingHostPlan()
        }
    }
    val assignments = buildList {
        val array = rawTasks
        for (index in 0 until minOf(array.length(), 8)) {
            val item = array.optJSONObject(index) ?: continue
            val participant = item.optString("participant").trim()
            val instruction = item.optString("instruction").trim().take(12_000)
            if (participant.isNotBlank() && instruction.isNotBlank()) {
                val dependencies = item.optJSONArray("depends_on")?.let { values ->
                    (0 until minOf(values.length(), 8)).map { values.optString(it).trim() }.filter(String::isNotBlank)
                }.orEmpty()
                add(MeetingHostAssignment(participant, instruction, dependencies))
            }
        }
    }
    val createAgents = buildList {
        val array = root.optJSONArray("create_agents") ?: return@buildList
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val profile = item.optString("profile_name").trim().lowercase()
            if (!Regex("[a-z0-9][a-z0-9_-]{1,47}").matches(profile)) continue
            add(
                MeetingHostAgentDraft(
                    profileName = profile,
                    displayName = item.optString("display_name").trim().take(80).ifBlank { profile },
                    summary = item.optString("summary").trim().take(2_000),
                    providerId = item.optString("provider_id").trim().takeIf { it.isNotBlank() },
                    modelId = item.optString("model_id").trim().takeIf { it.isNotBlank() },
                    modelReason = item.optString("model_reason").trim().take(1_000).takeIf { it.isNotBlank() },
                ),
            )
        }
    }
    return MeetingHostPlan(assignments, createAgents)
}

/** Accept fenced or prefaced JSON without greedily joining independent reasoning objects. */
private fun extractPlanJson(raw: String): JSONObject? {
    val bounded = raw.take(96_000)
    var start = -1
    var depth = 0
    var quoted = false
    var escaped = false
    bounded.forEachIndexed { index, char ->
        if (depth == 0) {
            if (char == '{') { start = index; depth = 1; quoted = false; escaped = false }
        } else if (quoted) {
            if (escaped) escaped = false
            else when (char) { '\\' -> escaped = true; '"' -> quoted = false }
        } else when (char) {
            '"' -> quoted = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) {
                    val candidate = try {
                        JSONObject(bounded.substring(start, index + 1))
                    } catch (_: org.json.JSONException) {
                        null
                    }
                    if (candidate?.optJSONArray("tasks") != null) return candidate
                }
            }
        }
    }
    return null
}

internal fun validPlanDependencies(assignments: List<MeetingHostAssignment>, allowed: List<String>): Boolean {
    val graph = assignments.associate { assignment ->
        val name = resolvePlannedProfile(assignment.participant, allowed) ?: return false
        name to assignment.dependsOn.map { resolvePlannedProfile(it, allowed) ?: return false }
    }
    return MeetingPlanScheduler.validDependencies(graph)
}

internal fun blindComparisonDispatch(
    text: String,
    routing: MeetingRoutingDecision,
    participants: List<MeetingParticipantEntity>,
    limit: Int,
): MeetingPlannedDispatch {
    val selected = when (routing) {
        is MeetingRoutingDecision.Direct -> listOf(routing.participant)
        is MeetingRoutingDecision.Parallel -> routing.participants
        else -> participants.filter { it.enabled && !it.isHost }.map { it.profileName }
    }
    val targets = selected.distinct().mapNotNull { profile ->
        participants.firstOrNull { it.enabled && !it.isHost && it.profileName == profile }
    }.take(limit).map { participant ->
        MeetingTarget(participant, "请独立提出解决方案，说明依据、优缺点与不确定性。\n\n$text")
    }
    return MeetingPlannedDispatch(targets)
}
