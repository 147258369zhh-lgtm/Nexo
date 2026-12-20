package io.github.mangi.nexo.fork.tasks

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

class PluginWatcherProposals(
    private val scope: CoroutineScope,
    private val repository: () -> ProactiveProposalStore,
) {
    fun emit(
        pluginId: String,
        watcherId: String,
        title: String,
        summary: String,
        urgency: String,
        actionPayloadJson: String,
        dedupKey: String,
    ) {
        val draft = buildPluginWatcherDraft(
            pluginId = pluginId,
            watcherId = watcherId,
            title = title,
            summary = summary,
            urgency = urgency,
            actionPayloadJson = actionPayloadJson,
            dedupKey = dedupKey,
        )
        scope.launch {
            tryProactiveSource { repository().submit(draft) }
        }
    }

    internal fun buildPluginWatcherDraft(
        pluginId: String,
        watcherId: String,
        title: String,
        summary: String,
        urgency: String,
        actionPayloadJson: String,
        dedupKey: String,
    ): ProactiveProposalDraft {
        val mappedUrgency = when (urgency.trim().lowercase()) {
            "critical", "high" -> ProactiveProposalUrgency.HIGH
            "low" -> ProactiveProposalUrgency.LOW
            else -> ProactiveProposalUrgency.NORMAL
        }
        val payloadObj = JSONObject(actionPayloadJson)
        payloadObj.put("pluginId", pluginId).put("watcherId", watcherId)
        return ProactiveProposalDraft(
            dedupKey = dedupKey.trim().ifBlank { "plugin2:$pluginId:$watcherId:${summary.hashCode()}" },
            category = ProactiveProposalCategory.PLUGIN,
            urgency = mappedUrgency,
            title = title.trim().ifBlank { pluginId }.take(60),
            shortSummary = summary.trim().take(80),
            sourcePackage = "plugin2:${pluginId.trim()}",
            actionType = ProactiveActions.ACTION_LOCAL_REVIEW_ONLY,
            actionPayloadJson = payloadObj.toString(),
            ttlMs = ProactiveActions.DEFAULT_TTL_MS,
            cooldownMs = AttentionGovernanceEngine.DEFAULT_COOLDOWN_MS,
        )
    }
}
