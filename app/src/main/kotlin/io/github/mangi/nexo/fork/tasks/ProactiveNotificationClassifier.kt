package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private val proactiveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal fun ProactiveNotificationClassifier.dispatchAsync(
    context: Context,
    packageName: String,
    title: String?,
    text: String?,
    subText: String?,
    postedAt: Long,
): ProactiveProposalDraft? {
    if (!AttentionGovernancePrefs.isNotificationClassifierEnabledFast(context)) return null
    val draft = classify(packageName, title, text, subText, postedAt) ?: return null
    val appContext = context.applicationContext ?: context
    proactiveScope.launch {
        try {
            ProactiveProposalRepository.forContext(appContext).submit(draft)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            AndroidAgentLogger.warn("Proactive notification submit failed: type=${err.safeLogType()}")
        }
    }
    return draft
}
