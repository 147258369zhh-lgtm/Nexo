package io.github.mangi.nexo.agent.model

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import io.github.mangi.nexo.agent.model.policy.NativeBackendLabelPolicy
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

data class NativeMemoryPlan(
    val settings: LocalModelRuntimeSettings,
    val estimatedWorkingSetBytes: Long,
    val availableRamBytes: Long,
    val reserveBytes: Long,
    val reducedContextWindow: Boolean,
)

/**
 * Persists the narrow window in which a native model load can terminate the process. Java
 * exceptions cannot contain a native signal or a GPU driver's SIGKILL, so the next process start reconciles this journal
 * with ApplicationExitInfo before another automatic launch can repeat the same dangerous path.
 *
 * A successful real conversation warm-up clears the active journal. A GPU native crash leaves the
 * same model on CPU for subsequent attempts, while two crashes of the exact model/backend/runtime
 * combination disable unattended automatic retries until the user chooses a different model.
 */
class NativeModelCrashGuard(
    private val applicationVersion: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private companion object {
        private const val PREFS = "nexo_local_model_native_crash_guard"
        private const val KEY_ATTEMPT = "active_attempt"
        private const val KEY_FAILURES = "native_failures"
        private const val KEY_DISCONNECTS = "host_disconnects"
        private const val MAX_FAILURE_RECORDS = 16
        const val FAILURE_COOLDOWN_MS = NativeModelFailurePolicy.FAILURE_COOLDOWN_MS
    }

    @Volatile private var appContext: Context? = null
    private val reconciled = AtomicBoolean(false)
    private val hotVerifiedTurns = mutableMapOf<String, Pair<Int, String?>>()

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        if (reconciled.compareAndSet(false, true)) reconcilePendingCrash(context.applicationContext)
        else reconcileHostDisconnects(context.applicationContext)
    }

    /**
     * Records a native phase before entering JNI. The write is committed synchronously because a
     * native crash can occur on the very next instruction and an async SharedPreferences write is
     * not guaranteed to reach disk.
     */
    @Synchronized
    fun beginAttempt(
        record: LocalModelRecord,
        engine: NativeModelEngine,
        backend: String,
        phase: String,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
        processId: Int = android.os.Process.myPid(),
        processName: String = Application.getProcessName(),
    ): NativeAttemptLease {
        val context = requireNotNull(appContext) { "本地模型崩溃保护尚未初始化" }
        if (reconciled.compareAndSet(false, true)) reconcilePendingCrash(context)
        val normalizedBackend = normalizeBackend(backend)
        val attempt = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = normalizedBackend,
            phase = phase.take(80),
            startedAt = nowMs(),
            processId = processId,
            processName = processName,
            attemptId = UUID.randomUUID().toString(),
        )
        if (launchKind == NativeLaunchKind.AUTOMATIC) {
            val now = nowMs()
            val failures = consecutiveFailures()
            check(!NativeModelCrashProtectionPolicy.automaticStartBlocked(attempt, failures, now)) {
                "上次自动启动在此模型、${attempt.backendLabel()}和当前运行库版本上连续崩溃两次；请手动选择 CPU、缩短上下文或更换模型后再试"
            }
        }
        preferences(context).edit().putString(KEY_ATTEMPT, attempt.toJson().toString()).commit()
        return NativeAttemptLease(this, attempt, persistent = true)
    }

    /**
     * Lightweight per-turn guard: avoids blocking SharedPreferences.commit() fsync calls on every
     * hot generation turn once this model+engine+backend already passed cold startup & first turn.
     */
    @Synchronized
    fun beginTurnAttempt(
        record: LocalModelRecord,
        engine: NativeModelEngine,
        backend: String,
        phase: String,
        processId: Int = android.os.Process.myPid(),
        processName: String = Application.getProcessName(),
    ): NativeAttemptLease {
        val context = requireNotNull(appContext) { "本地模型崩溃保护尚未初始化" }
        val normalizedBackend = normalizeBackend(backend)
        val attempt = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = normalizedBackend,
            phase = phase.take(80),
            startedAt = nowMs(),
            processId = processId,
            processName = processName,
            attemptId = UUID.randomUUID().toString(),
        )
        if (hotVerifiedTurns[attempt.signature()] == attempt.host) {
            return NativeAttemptLease(this, attempt, persistent = false)
        }
        preferences(context).edit().putString(KEY_ATTEMPT, attempt.toJson().toString()).commit()
        return NativeAttemptLease(this, attempt, persistent = true)
    }

    @Synchronized
    fun phase(attempt: NativeAttemptLease, phase: String) {
        if (attempt.state != NativeAttemptLease.State.ACTIVE) return
        attempt.snapshot = attempt.snapshot.copy(phase = phase.take(80))
        if (!attempt.persistent) return
        val prefs = appContext?.let(::preferences) ?: return
        if (readAttempt(prefs)?.attemptId == attempt.snapshot.attemptId) {
            prefs.edit().putString(KEY_ATTEMPT, attempt.snapshot.toJson().toString()).commit()
        }
    }

    /** Disarm only when the whole native turn completed. */
    @Synchronized
    internal fun healthy(attempt: NativeAttemptLease) {
        if (attempt.state != NativeAttemptLease.State.ACTIVE) return
        attempt.state = NativeAttemptLease.State.COMPLETED
        if (!attempt.persistent) return
        val context = appContext ?: return
        val prefs = preferences(context)
        if (readAttempt(prefs)?.attemptId != attempt.snapshot.attemptId) return
        hotVerifiedTurns[attempt.snapshot.signature()] = attempt.snapshot.host
        prefs.edit().remove(KEY_ATTEMPT).commit()
        reconcileHostDisconnects(context, healthy = attempt.snapshot)
        clearConsecutiveFailure(context, attempt.snapshot)
    }

    /**
     * Completes a load attempt whose token warm-up was skipped: clears the in-flight breadcrumb
     * without marking the host hot-verified, without superseding unresolved disconnects, and
     * without resetting prior failure history.
     */
    @Synchronized
    fun finishWarmupSkipped(attempt: NativeAttemptLease) {
        if (attempt.state != NativeAttemptLease.State.ACTIVE) return
        attempt.state = NativeAttemptLease.State.COMPLETED
        if (!attempt.persistent) return
        val context = appContext ?: return
        val prefs = preferences(context)
        if (readAttempt(prefs)?.attemptId == attempt.snapshot.attemptId) {
            prefs.edit().remove(KEY_ATTEMPT).commit()
        }
    }

    /**
     * Returns true when a prior native crash (within cooldown) or an unresolved remote-host
     * disconnect exists for this model, engine, and backend.
     */
    @Synchronized
    fun hasUnresolvedCrashOrDisconnect(
        record: LocalModelRecord,
        engine: NativeModelEngine,
        backend: String,
    ): Boolean {
        val context = appContext ?: return false
        reconcileHostDisconnects(context)
        val probe = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = normalizeBackend(backend),
            phase = "probe",
            startedAt = 0L,
        )
        val now = nowMs()
        val hasRecentFailure = readFailures(preferences(context)).any {
            it.matches(probe, includeBackend = true) && it.isWithinCooldown(now)
        }
        if (hasRecentFailure) return true
        val raw = preferences(context).getString(KEY_DISCONNECTS, null) ?: return false
        val rows = disconnectRows(raw)
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.optBoolean("resolved") || row.optBoolean("superseded")) continue
            val attempt = decodeAttempt(row) ?: continue
            if (attempt.modelSha256 == probe.modelSha256 &&
                attempt.engine == probe.engine &&
                attempt.backend == probe.backend
            ) {
                return true
            }
        }
        return false
    }

    /** A managed Kotlin failure is not a native process crash and must not permanently quarantine. */
    @Synchronized
    fun failed(attempt: NativeAttemptLease) {
        if (attempt.state != NativeAttemptLease.State.ACTIVE) return
        attempt.state = NativeAttemptLease.State.FAILED
        if (!attempt.persistent) return
        val context = appContext ?: return
        val active = readAttempt(preferences(context))
        if (active?.attemptId == attempt.snapshot.attemptId) {
            preferences(context).edit().remove(KEY_ATTEMPT).commit()
        }
    }

    @Synchronized
    fun hostDisconnected(attempt: NativeAttemptLease) {
        val context = appContext ?: return
        // A managed catch may already have disarmed this lease before the outer IPC catch.
        if (attempt.state == NativeAttemptLease.State.DISCONNECTED) {
            reconcileHostDisconnects(context)
            return
        }
        hotVerifiedTurns.entries.removeAll { it.value == attempt.snapshot.host }
        if (attempt.state == NativeAttemptLease.State.COMPLETED) return
        attempt.state = NativeAttemptLease.State.DISCONNECTED
        reconcileHostDisconnects(context, attempt.snapshot)
    }

    fun gpuRequiresCpuFallback(record: LocalModelRecord, engine: NativeModelEngine): Boolean {
        val attempt = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = "gpu",
            phase = "probe",
            startedAt = 0L,
        )
        val now = nowMs()
        // A UI/app update does not replace the native engine or repair a GPU driver.
        // Keep this fallback until the native runtime changes or the 24h cooldown decays.
        return NativeModelCrashProtectionPolicy.shouldForceCpuFallback(attempt, consecutiveFailures(), now)
    }

    fun recentAutomaticBlockReason(record: LocalModelRecord, engine: NativeModelEngine): String? {
        val prefix = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = "",
            phase = "probe",
            startedAt = 0L,
        )
        val now = nowMs()
        return NativeModelCrashProtectionPolicy.recentAutomaticBlockReason(prefix, consecutiveFailures(), now)
    }

    fun automaticStartBlocked(
        record: LocalModelRecord,
        engine: NativeModelEngine,
        backend: String,
    ): Boolean {
        val probe = NativeAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            engine = engine,
            runtimeId = currentRuntimeId(engine),
            backend = normalizeBackend(backend),
            phase = "probe",
            startedAt = 0L,
        )
        val now = nowMs()
        return NativeModelCrashProtectionPolicy.automaticStartBlocked(probe, consecutiveFailures(), now)
    }

    /**
     * Reads active crash-guard protection status (within 24h decay cooldown) for a single model.
     */
    @Synchronized
    fun statusForModel(context: Context, record: LocalModelRecord): NativeCrashGuardStatus? {
        initialize(context)
        val now = nowMs()
        val failures = readFailures(preferences(context))
        return buildModelGuardStatus(record, failures, now)
    }

    /**
     * Reads active crash-guard protection statuses for all provided models in one preferences read.
     */
    @Synchronized
    fun activeStatuses(context: Context, models: List<LocalModelRecord>): Map<String, NativeCrashGuardStatus> {
        if (models.isEmpty()) return emptyMap()
        initialize(context)
        val now = nowMs()
        val failures = readFailures(preferences(context))
        if (failures.isEmpty()) return emptyMap()
        return buildMap {
            models.forEach { record ->
                buildModelGuardStatus(record, failures, now)?.let { status ->
                    put(record.id, status)
                }
            }
        }
    }

    /**
     * Manually clears crash-guard quarantine, GPU->CPU fallback markers, and unresolved disconnect
     * entries for [modelId] (matching by recordId or modelSha256) so the user can retry immediately.
     */
    @Synchronized
    fun resetCrashGuard(context: Context, modelId: String, modelSha256: String? = null): Boolean {
        val appCtx = context.applicationContext
        appContext = appCtx
        val prefs = preferences(appCtx)
        val edit = prefs.edit()
        var cleared = false

        val failures = readFailures(prefs)
        val remainingFailures = failures.filterNot { failure ->
            failure.recordId == modelId || (!modelSha256.isNullOrBlank() && failure.modelSha256 == modelSha256)
        }
        if (remainingFailures.size != failures.size) {
            writeFailures(edit, remainingFailures)
            cleared = true
        }

        val activeAttempt = readAttempt(prefs)
        if (activeAttempt != null && (activeAttempt.recordId == modelId ||
                (!modelSha256.isNullOrBlank() && activeAttempt.modelSha256 == modelSha256))
        ) {
            edit.remove(KEY_ATTEMPT)
            cleared = true
        }

        val rawDisconnects = prefs.getString(KEY_DISCONNECTS, null)
        if (rawDisconnects != null) {
            val rows = runCatching { JSONArray(rawDisconnects) }.getOrNull()
            if (rows != null) {
                val kept = JSONArray()
                var dropped = false
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val matchesId = row.optString("recordId") == modelId
                    val matchesSha = !modelSha256.isNullOrBlank() && row.optString("modelSha256") == modelSha256
                    if (matchesId || matchesSha) {
                        dropped = true
                    } else {
                        kept.put(row)
                    }
                }
                if (dropped) {
                    if (kept.length() == 0) edit.remove(KEY_DISCONNECTS)
                    else edit.putString(KEY_DISCONNECTS, kept.toString())
                    cleared = true
                }
            }
        }

        if (!modelSha256.isNullOrBlank()) {
            hotVerifiedTurns.keys.removeAll { it.startsWith("$modelSha256|") }
        }
        if (cleared) edit.commit()
        return cleared
    }

    private fun buildModelGuardStatus(
        record: LocalModelRecord,
        failures: List<NativeModelFailure>,
        now: Long,
    ): NativeCrashGuardStatus? {
        val matching = failures.filter { failure ->
            val matchesModel = failure.recordId == record.id ||
                (record.sha256.isNotBlank() && failure.modelSha256 == record.sha256)
            matchesModel && failure.isWithinCooldown(now)
        }
        if (matching.isEmpty()) return null
        val latest = matching.maxByOrNull { it.lastCrashAt } ?: matching.first()
        val maxCount = matching.maxOf { it.consecutiveCount }
        val gpuFallback = matching.any { it.backend == "gpu" }
        val autoBlocked = matching.any { it.consecutiveCount >= 2 }
        val remainingMs = matching.maxOf { failure ->
            val ref = failure.recordedAt.takeIf { it > 0L } ?: failure.lastCrashAt
            if (ref <= 0L) FAILURE_COOLDOWN_MS else (FAILURE_COOLDOWN_MS - (now - ref)).coerceAtLeast(0L)
        }
        return NativeCrashGuardStatus(
            recordId = record.id,
            activeFailureCount = maxCount,
            gpuForcedCpuFallback = gpuFallback,
            automaticStartBlocked = autoBlocked,
            remainingCooldownMs = remainingMs,
            lastBackend = latest.backend,
            lastPhase = latest.lastPhase,
            lastDescription = latest.lastDescription,
        )
    }

    /**
     * Keeps large native allocations below the system pressure point. When a long context no
     * longer fits, the context is lowered to a safe floor before the native runtime is entered.
     */
    fun memoryPlan(
        context: Context,
        record: LocalModelRecord,
        settings: LocalModelRuntimeSettings,
        engine: NativeModelEngine,
    ): NativeMemoryPlan {
        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        val maxContext = supportedContext(record.format, settings.contextWindow)
        val budget = NativeModelMemoryBudget.plan(
            recordSizeBytes = record.sizeBytes,
            requestedContextWindow = settings.contextWindow,
            maxContextWindow = maxContext,
            availableRamBytes = memory.availMem,
            totalMemoryBytes = memory.totalMem,
            lowMemory = memory.lowMemory,
            engine = engine,
        )
        return NativeMemoryPlan(
            settings = settings.copy(contextWindow = budget.contextWindow),
            estimatedWorkingSetBytes = budget.estimatedWorkingSetBytes,
            availableRamBytes = budget.availableRamBytes,
            reserveBytes = budget.reserveBytes,
            reducedContextWindow = budget.reducedContextWindow,
        )
    }

    private fun exitReasonLabel(exit: ApplicationExitInfo?): String = when (exit?.reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash"
        ApplicationExitInfo.REASON_CRASH -> "process-crash"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory"
        ApplicationExitInfo.REASON_SIGNALED -> "signal-${exit.status}"
        null -> "unobserved"
        else -> "reason-${exit.reason}"
    }

    @Synchronized
    internal fun reconcilePendingCrash(context: Context) {
        reconcileHostDisconnects(context)
        val prefs = preferences(context)
        val active = readAttempt(prefs) ?: return
        val isRemoteHost = active.processName != null && active.processName != Application.getProcessName()
        val exit = findExit(context, active)
        if (isRemoteHost) {
            // The app can restart between journalling the remote call and observing Binder death,
            // or before Android flushes ApplicationExitInfo. Always migrate remote attempts into
            // KEY_DISCONNECTS so delayed exit evidence is preserved even when findExit() is null.
            reconcileHostDisconnects(context, lost = active, observedAt = exit?.timestamp ?: nowMs())
            return
        }
        val edit = prefs.edit().remove(KEY_ATTEMPT)
        if (exit != null && isNativeAttemptExit(active, exit, context.packageName)) {
            val failures = readFailures(prefs).toMutableList()
            recordNativeFailure(failures, active, exit)
            writeFailures(edit, failures)
        }
        edit.commit()
    }

    // Reject only the malformed row. A valid neighbour may be the only record of a host death.
    private fun disconnectRows(raw: String?): JSONArray {
        val valid = JSONArray()
        if (raw == null) return valid
        val stored = runCatching { JSONArray(raw) }.getOrNull() ?: return valid
        for (index in 0 until stored.length()) {
            val row = stored.optJSONObject(index) ?: continue
            if (row.optLong("disconnectedAt", -1L) < 0 || decodeAttempt(row) == null) continue
            valid.put(row)
        }
        return valid
    }

    // Exit history can appear after Binder death. Bound its event timestamp, not the time of lookup.
    private fun reconcileHostDisconnects(context: Context, lost: NativeAttempt? = null,
        healthy: NativeAttempt? = null, observedAt: Long = nowMs()) {
        val prefs = preferences(context)
        val raw = prefs.getString(KEY_DISCONNECTS, null)
        if (raw == null && lost == null) return
        val rows = disconnectRows(raw)
        val edit = prefs.edit()
        var changed = false
        if (lost != null) {
            if (readAttempt(prefs)?.attemptId == lost.attemptId) {
                edit.remove(KEY_ATTEMPT)
                changed = true
            }
            val alreadyObserved = (0 until rows.length()).any { index ->
                val row = rows.getJSONObject(index)
                row.optString("attemptId") == lost.attemptId || (row.optInt("processId") == lost.processId &&
                    row.optString("processName") == lost.processName && lost.startedAt <= row.getLong("disconnectedAt"))
            }
            if (!alreadyObserved) {
                if (rows.length() >= MAX_FAILURE_RECORDS) rows.remove(0)
                rows.put(lost.toJson().put("disconnectedAt", observedAt).put("exitReason", "unobserved")
                    .put("description", "宿主 Binder 已断开，系统退出原因尚未确认"))
                changed = true
            }
        }
        var failures: MutableList<NativeModelFailure>? = null
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.optBoolean("resolved")) continue
            val attempt = decodeAttempt(row) ?: continue
            val observed = row.getLong("disconnectedAt")
            if (healthy != null && healthy.startedAt >= observed && healthy.signature() == attempt.signature() &&
                !row.optBoolean("superseded")) {
                row.put("superseded", true)
                changed = true
            }
            val exit = findExit(context, attempt, observed + 2_000L)
            if (exit != null && exit.reason != ApplicationExitInfo.REASON_UNKNOWN) {
                row.put("resolved", true).put("exitReason", exitReasonLabel(exit))
                    .put("description", exit.description?.take(180).orEmpty()).put("exitAt", exit.timestamp)
                if (!row.optBoolean("superseded") && isNativeAttemptExit(attempt, exit, context.packageName)) {
                    val records = failures ?: readFailures(prefs).toMutableList().also { failures = it }
                    recordNativeFailure(records, attempt, exit)
                }
                changed = true
            }
        }
        if (changed) {
            failures?.let { writeFailures(edit, it) }
            edit.putString(KEY_DISCONNECTS, rows.toString()).commit()
        }
    }

    private fun findExit(context: Context, attempt: NativeAttempt, latest: Long = Long.MAX_VALUE): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            activity.getHistoricalProcessExitReasons(context.packageName, attempt.processId, 20)
                .asSequence()
                .filter { matchesHost(attempt, it, context.packageName) && it.timestamp <= latest }
                .maxWithOrNull(compareBy<ApplicationExitInfo>(
                    { isNativeAttemptExit(attempt, it, context.packageName) }, { it.reason != ApplicationExitInfo.REASON_UNKNOWN }, { it.timestamp }))
        }.getOrNull()
    }

    internal fun isNativeAttemptExit(
        attempt: NativeAttempt,
        exit: ApplicationExitInfo,
        defaultProcessName: String,
    ): Boolean {
        if (!matchesHost(attempt, exit, defaultProcessName)) return false
        if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) return true
        // Qualcomm OpenCL can terminate the host with SIGKILL from os_exit(), without a
        // tombstone or REASON_CRASH_NATIVE. An armed GPU journal is the scoped evidence:
        // force-stop, package updates and low-memory exits retain their distinct reasons.
        return exit.reason == ApplicationExitInfo.REASON_SIGNALED &&
            exit.status == 9 && attempt.backend == "gpu" &&
            (attempt.processName == null || attempt.processName == defaultProcessName || attempt.processName == Application.getProcessName() ||
                exit.description.orEmpty().contains("exit_self_${exit.pid}_"))
    }

    private fun matchesHost(attempt: NativeAttempt, exit: ApplicationExitInfo, defaultProcessName: String) =
        exit.timestamp >= attempt.startedAt && (attempt.processId <= 0 || exit.pid == attempt.processId) &&
            exit.processName == (attempt.processName ?: defaultProcessName)

    private fun recordNativeFailure(
        records: MutableList<NativeModelFailure>,
        attempt: NativeAttempt,
        exit: ApplicationExitInfo,
    ) {
        val now = nowMs()
        val index = records.indexOfFirst { it.matches(attempt, includeBackend = true) }
        val previous = records.getOrNull(index)
        val previousCount = if (previous != null && previous.isWithinCooldown(now)) previous.consecutiveCount else 0
        val updated = NativeModelFailure(
            recordId = attempt.recordId,
            modelSha256 = attempt.modelSha256,
            engine = attempt.engine,
            backend = attempt.backend,
            runtimeId = attempt.runtimeId,
            consecutiveCount = (previousCount + 1).coerceAtMost(99),
            lastPhase = attempt.phase,
            lastCrashAt = exit.timestamp,
            lastDescription = exit.description?.take(180) ?: exitReasonLabel(exit),
            recordedAt = now,
        )
        if (index >= 0) records[index] = updated else records += updated
    }

    private fun writeFailures(edit: SharedPreferences.Editor, records: List<NativeModelFailure>) {
        val encoded = JSONArray()
        records.sortedByDescending { it.lastCrashAt }
            .take(MAX_FAILURE_RECORDS)
            .forEach { encoded.put(it.toJson()) }
        edit.putString(KEY_FAILURES, encoded.toString())
    }

    @Synchronized
    private fun clearConsecutiveFailure(context: Context, attempt: NativeAttempt) {
        val records = readFailures(preferences(context))
        val index = records.indexOfFirst { it.matches(attempt, includeBackend = true) }
        if (index < 0 || records[index].consecutiveCount == 0) return
        val encoded = JSONArray()
        records.forEachIndexed { current, record ->
            encoded.put(if (current == index) record.copy(consecutiveCount = 0).toJson() else record.toJson())
        }
        preferences(context).edit().putString(KEY_FAILURES, encoded.toString()).commit()
    }

    @Synchronized
    private fun consecutiveFailures(): List<NativeModelFailure> {
        val context = appContext ?: return emptyList()
        reconcileHostDisconnects(context)
        return readFailures(preferences(context))
    }

    private fun readFailures(prefs: SharedPreferences): List<NativeModelFailure> {
        val raw = prefs.getString(KEY_FAILURES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.let(::decodeFailure)?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun readAttempt(prefs: android.content.SharedPreferences): NativeAttempt? =
        prefs.getString(KEY_ATTEMPT, null)?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()?.let(::decodeAttempt)
        }

    private fun currentRuntimeId(engine: NativeModelEngine): String =
        "${applicationVersion}/${engine.runtimeId}"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun supportedContext(format: LocalModelFormat, requested: Int): Int = when (format) {
        LocalModelFormat.LITERT_LM -> requested.coerceIn(NativeModelMemoryBudget.MIN_CONTEXT_WINDOW, 32_768)
        LocalModelFormat.GGUF -> requested.coerceIn(NativeModelMemoryBudget.MIN_CONTEXT_WINDOW, 131_072)
        else -> requested.coerceIn(NativeModelMemoryBudget.MIN_CONTEXT_WINDOW, 32_768)
    }

    private fun normalizeBackend(backend: String): String = NativeBackendLabelPolicy.normalize(backend)

}

class NativeAttemptLease internal constructor(
    private val guard: NativeModelCrashGuard,
    internal var snapshot: NativeAttempt,
    internal val persistent: Boolean = true,
) {
    internal enum class State { ACTIVE, FAILED, COMPLETED, DISCONNECTED }
    internal var state = State.ACTIVE

    /** Marks that native generation produced text. The breadcrumb intentionally stays armed. */
    fun firstTokenReceived() = Unit

    /** Disarms the crash breadcrumb only after the whole native turn completed successfully. */
    fun completed() = guard.healthy(this)

    internal fun markPhase(phase: String) = guard.phase(this, phase)
}
