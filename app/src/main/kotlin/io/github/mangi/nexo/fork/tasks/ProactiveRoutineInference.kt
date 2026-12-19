package io.github.mangi.nexo.fork.tasks

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val SCAN_INTERVAL_MS = 6L * 60L * 60L * 1_000L
private const val LOOKBACK_MS = 14L * 24L * 60L * 60L * 1_000L

private val ignoredPackages = setOf(
    "android",
    "com.android.systemui",
    "com.android.launcher",
    "com.android.launcher3",
    "com.oppo.launcher",
    "com.miui.home",
    "com.huawei.android.launcher",
    "io.github.zhh_lgtm.nexo",
    "io.github.mangi.nexo",
)

internal suspend fun ProactiveRoutineInference.analyzeAndSubmitIfDue(
    context: Context,
    nowMs: Long = System.currentTimeMillis(),
    minIntervalMs: Long = SCAN_INTERVAL_MS,
): List<ProactiveProposalEntity> = withContext(Dispatchers.IO) {
    val appContext = context.applicationContext ?: context
    val prefs = AttentionGovernancePrefs(appContext)
    val settings = prefs.readSettings()
    if (!settings.enabled || !settings.routineInferenceEnabled) return@withContext emptyList()
    if (nowMs - prefs.lastRoutineScanAt() in 0L until minIntervalMs) {
        return@withContext emptyList()
    }

    val db = NexoAutomationDatabase.get(appContext)
    val definitions = db.agentTaskDao().definitionsNow()
    val defById = definitions.associateBy { it.id }
    val scheduledDefIds = db.agentTaskDao().schedulesNow()
        .filter { !it.paused }
        .mapTo(hashSetOf()) { it.definitionId }
    val existingLabels = definitions
        .filter { it.enabled && (it.id in scheduledDefIds || it.title.startsWith("习惯提醒")) }
        .flatMapTo(hashSetOf()) { normalizeExistingRoutineLabels(it.title) }

    val observations = mutableListOf<RoutineObservation>()
    // 1. Repeated manual task runs (same definition triggered manually at similar time across days)
    for (def in definitions) {
        val runs = db.agentTaskDao().runsForDefinition(def.id)
            .filter { it.createdAt >= nowMs - LOOKBACK_MS && it.scheduleId == null }
        for (run in runs) {
            observations += RoutineObservation(
                patternKey = "task:${def.id}",
                label = defById[run.definitionId]?.title ?: def.title,
                timestampMs = run.createdAt,
            )
        }
    }

    // 2. Optional UsageStats app-open habits (graceful 0-crash skip if Usage Access not granted)
    if (AutomationTriggers.hasUsageAccess(appContext)) {
        tryProactiveSource {
            val usm = appContext.getSystemService(UsageStatsManager::class.java)
            val events = usm?.queryEvents(nowMs - LOOKBACK_MS, nowMs)
            if (events != null) {
                val event = UsageEvents.Event()
                val labels = mutableMapOf<String, String>()
                while (events.hasNextEvent()) {
                    currentCoroutineContext().ensureActive()
                    events.getNextEvent(event)
                    if (event.eventType != UsageEvents.Event.ACTIVITY_RESUMED) continue
                    val pkg = event.packageName ?: continue
                    if (pkg in ignoredPackages || pkg.contains("launcher", ignoreCase = true)) continue
                    observations += RoutineObservation(
                        patternKey = "app:$pkg",
                        label = labels.getOrPut(pkg) { resolveAppLabel(appContext, pkg) },
                        timestampMs = event.timeStamp,
                    )
                }
            }
        }
    }

    val detected = detectRoutines(observations, existingNormalizedLabels = existingLabels)

    val repo = ProactiveProposalRepository.forContext(appContext)
    val proposals = detected.mapNotNull { routine ->
        repo.submit(toProposalDraft(routine), allowHeadsUpNotification = false).proposal
    }
    currentCoroutineContext().ensureActive()
    prefs.markRoutineScanAt(nowMs)
    proposals
}

private fun resolveAppLabel(context: Context, packageName: String): String = tryProactiveSource {
    val info = context.packageManager.getApplicationInfo(
        packageName,
        PackageManager.ApplicationInfoFlags.of(0),
    )
    context.packageManager.getApplicationLabel(info).toString().trim().ifBlank { packageName }
}.getOrDefault(packageName)
