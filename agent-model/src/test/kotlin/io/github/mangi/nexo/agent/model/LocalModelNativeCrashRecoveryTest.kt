package io.github.mangi.nexo.agent.model

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalModelNativeCrashRecoveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("nexo_local_model_native_crash_guard", Context.MODE_PRIVATE)
    private val record = LocalModelRecord(
        id = "gguf", displayName = "model", fileName = "model.gguf", format = LocalModelFormat.GGUF,
        sizeBytes = 100, sha256 = "a".repeat(64), sourceUrl = null, installedAt = 1,
    )
    private fun attempt(backend: String = "gpu") = NativeAttempt(
        recordId = record.id, modelSha256 = record.sha256, engine = NativeModelEngine.LLAMA_CPP,
        runtimeId = "test/1/${NativeModelEngine.LLAMA_CPP.runtimeId}",
        backend = backend, phase = "warmup-generate", startedAt = 1_000,
        processId = 1234, processName = context.packageName,
    )
    private fun exit(
        reason: Int = ApplicationExitInfo.REASON_SIGNALED,
        status: Int = 9,
        pid: Int = 1234,
        processName: String = context.packageName,
        timestamp: Long = 2_000,
        description: String = "exit_self_${pid}_10613",
    ): ApplicationExitInfo = ApplicationExitInfoBuilder.newBuilder()
        .setReason(reason).setStatus(status).setPid(pid).setProcessName(processName)
        .setTimestamp(timestamp).setDescription(description).build()

    @Before fun setUp() {
        prefs.edit().clear().commit()
        guard.initialize(context)
    }

    @After fun tearDown() {
        prefs.edit().clear().commit()
    }

    private fun reconcile(value: NativeAttempt, failure: ApplicationExitInfo = exit()) {
        prefs.edit().putString("active_attempt", value.toJson().toString()).commit()
        shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(failure)
        guard.reconcilePendingCrash(context)
    }

    @Test fun mnnNativeAttemptPersistsDedicatedHostPidAndProcessName() {
        val mnnRecord = record.copy(id = "mnn", format = LocalModelFormat.MNN)
        val lease = guard.beginAttempt(
            record = mnnRecord,
            engine = NativeModelEngine.MNN,
            backend = "cpu-4",
            phase = "generation",
            processId = 5678,
            processName = "${context.packageName}:mnn",
        )
        val stored = org.json.JSONObject(prefs.getString("active_attempt", null)!!)
        assertEquals(5678, stored.getInt("processId"))
        assertEquals("${context.packageName}:mnn", stored.getString("processName"))
        guard.failed(lease)
    }

    @Test fun adrenoSigkillDuringGpuWarmupFallsBackToCpu() {
        reconcile(attempt())
        assertTrue(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LLAMA_CPP))
        assertFalse(guard.automaticStartBlocked(record, NativeModelEngine.LLAMA_CPP, "cpu-6"))
        assertFalse(prefs.contains("active_attempt"))
    }

    @Test fun legacyJournalAndAppUpdatesRetainFallbackForTheSameNativeRuntime() {
        val legacy = attempt().copy(runtimeId = "0.7.14-debug/2026111707/${NativeModelEngine.LLAMA_CPP.runtimeId}")
            .toJson().apply { remove("processId"); remove("processName") }
        prefs.edit().putString("active_attempt", legacy.toString()).commit()
        shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(exit())
        guard.reconcilePendingCrash(context)
        assertTrue(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LLAMA_CPP))
        assertFalse(guard.gpuRequiresCpuFallback(record.copy(sha256 = "b".repeat(64)), NativeModelEngine.LLAMA_CPP))
        assertFalse(guard.gpuRequiresCpuFallback(record, NativeModelEngine.MNN))
    }

    @Test fun replacedNativeRuntimeDoesNotInheritOldGpuFailures() {
        reconcile(attempt().copy(runtimeId = "0.7.14-debug/2026111707/llama.cpp@older-native"))
        assertFalse(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LLAMA_CPP))
    }

    @Test fun unrelatedExitsDoNotQuarantineTheModel() {
        listOf(
            exit(pid = 5678),
            exit(processName = "${context.packageName}:artwork"),
            exit(timestamp = 999),
            exit(reason = ApplicationExitInfo.REASON_USER_REQUESTED),
            exit(reason = ApplicationExitInfo.REASON_PACKAGE_UPDATED),
            exit(reason = ApplicationExitInfo.REASON_LOW_MEMORY),
            exit(status = 15),
        ).forEach { unrelated ->
            assertFalse(unrelated.toString(), guard.isNativeAttemptExit(attempt(), unrelated, context.packageName))
        }
        assertFalse(guard.isNativeAttemptExit(attempt("cpu-6"), exit(), context.packageName))
    }

    @Test fun repeatedConfirmedCpuNativeCrashesStillStopAutomaticRetries() {
        repeat(2) { reconcile(attempt("cpu-6"), exit(reason = ApplicationExitInfo.REASON_CRASH_NATIVE)) }
        assertTrue(guard.automaticStartBlocked(record, NativeModelEngine.LLAMA_CPP, "cpu-6"))
        assertFalse(guard.automaticStartBlocked(record, NativeModelEngine.LLAMA_CPP, "cpu-4"))
    }

    @Test fun healthyCpuRunDoesNotReenableTheFailedGpu() {
        reconcile(attempt())
        guard.beginAttempt(record, NativeModelEngine.LLAMA_CPP, "cpu-6", "generation").completed()
        assertTrue(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LLAMA_CPP))
    }

    @Test fun newJournalRecordsTheExactHostProcess() {
        val lease = guard.beginAttempt(record, NativeModelEngine.LLAMA_CPP, "gpu", "native-load")
        val json = org.json.JSONObject(prefs.getString("active_attempt", null)!!)
        assertEquals(android.os.Process.myPid(), json.getInt("processId"))
        assertEquals(Application.getProcessName(), json.getString("processName"))
        guard.failed(lease)
        assertFalse(prefs.contains("active_attempt"))
    }

    private var clock = System.currentTimeMillis()
    private val guard = NativeModelCrashGuard("test/1") { clock }
    private val engine = NativeModelEngine.LLAMA_CPP
    private val hostName get() = "${context.packageName}:gguf"
    private fun remote(pid: Int, backend: String = "gpu") =
        guard.beginAttempt(record, engine, backend, "load", processId = pid, processName = hostName)

    private fun addExit(lease: NativeAttemptLease, reason: Int, description: String = "OS exit") {
        val host = lease.snapshot
        shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
            exit(reason = reason, pid = host.processId, processName = host.processName!!,
                timestamp = host.startedAt, description = description))
    }

    @Test fun hotRemoteDeathCountsOnceAndReplacementHostStartsCold() {
        val cold = remote(7070)
        val journal = org.json.JSONObject(prefs.getString("active_attempt", null)!!)
        assertEquals(7070, journal.getInt("processId"))
        assertEquals(hostName, journal.getString("processName"))
        cold.completed()
        fun turn(pid: Int) = guard.beginTurnAttempt(record, engine, "gpu", "turn", pid, hostName)
        val hot = turn(7070)
        val sibling = turn(7070)
        assertFalse(hot.persistent)
        hot.markPhase("decode")
        addExit(hot, ApplicationExitInfo.REASON_CRASH_NATIVE)
        guard.hostDisconnected(hot)
        guard.hostDisconnected(sibling)
        hot.completed()
        guard.hostDisconnected(hot)
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
        val failures = org.json.JSONArray(prefs.getString("native_failures", null)!!)
        assertEquals("decode", failures.getJSONObject(0).getString("lastPhase"))
        val replacement = turn(7071)
        assertTrue(replacement.persistent)
        addExit(replacement, ApplicationExitInfo.REASON_CRASH_NATIVE)
        guard.hostDisconnected(replacement)
        assertTrue(guard.automaticStartBlocked(record, engine, "gpu"))
        assertFalse(guard.automaticStartBlocked(record, engine, "cpu-4"))
    }

    @Test fun delayedRemoteEvidenceSurvivesCleanupAndOnlyMatchesDeadHost() {
        val lost = remote(8100)
        guard.failed(lost)
        guard.hostDisconnected(lost)
        val pending = org.json.JSONArray(prefs.getString("host_disconnects", null)!!).getJSONObject(0)
        assertEquals("unobserved", pending.getString("exitReason"))
        val current = remote(8101, "cpu-4")
        val history = shadowOf(context.getSystemService(ActivityManager::class.java))
        history.addApplicationExitInfo(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, pid = 8100,
            processName = context.packageName, timestamp = lost.snapshot.startedAt))
        history.addApplicationExitInfo(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, pid = 8100,
            processName = hostName, timestamp = pending.getLong("disconnectedAt") + 60_000))
        assertFalse(guard.gpuRequiresCpuFallback(record, engine))
        addExit(lost, ApplicationExitInfo.REASON_CRASH_NATIVE)
        guard.hostDisconnected(lost)
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
        assertEquals(8101, org.json.JSONObject(prefs.getString("active_attempt", null)!!).getInt("processId"))
        current.completed()
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
    }

    @Test fun reclaimedOrUnexplainedRemoteHostsDoNotQuarantineGpu() {
        listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_SIGNALED).forEachIndexed { i, reason ->
            val lease = remote(9000 + i)
            addExit(lease, reason)
            guard.hostDisconnected(lease)
        }
        val unknown = remote(9010)
        guard.hostDisconnected(unknown)
        assertFalse(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
        val confirmed = remote(9011)
        addExit(confirmed, ApplicationExitInfo.REASON_SIGNALED, "exit_self_9011_10613")
        guard.hostDisconnected(confirmed)
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
    }

    @Test fun startupReconciliationAndLateBinderCallbackCountTheSameExitOnce() {
        val lost = remote(5010)
        addExit(lost, ApplicationExitInfo.REASON_CRASH_NATIVE)
        guard.reconcilePendingCrash(context)
        val replacement = remote(5011)
        guard.hostDisconnected(lost)
        guard.failed(lost)
        lost.markPhase("late cleanup")
        lost.completed()
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
        val active = org.json.JSONObject(prefs.getString("active_attempt", null)!!)
        assertEquals(replacement.snapshot.attemptId, active.getString("attemptId"))
        assertEquals("load", active.getString("phase"))
    }

    @Test fun delayedOldCrashDoesNotUndoNewHealthyGpuTurn() {
        val old = remote(5000)
        guard.hostDisconnected(old)
        remote(5001).completed()
        addExit(old, ApplicationExitInfo.REASON_CRASH_NATIVE)
        assertFalse(guard.gpuRequiresCpuFallback(record, engine))
        val death = org.json.JSONArray(prefs.getString("host_disconnects", null)!!).getJSONObject(0)
        assertEquals("native-crash", death.getString("exitReason"))
    }

    @Test fun damagedDisconnectRowDoesNotPreventRecoveryOfAnotherHost() {
        val lease = remote(7001)
        guard.hostDisconnected(lease)
        val rows = org.json.JSONArray(prefs.getString("host_disconnects", null)!!)
        val damaged = org.json.JSONArray().put("invalid").put(attempt().toJson()).put(rows.getJSONObject(0))
        prefs.edit().putString("host_disconnects", damaged.toString()).commit()
        addExit(lease, ApplicationExitInfo.REASON_CRASH_NATIVE)
        guard.initialize(context)
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
        assertTrue(guard.resetCrashGuard(context, record.id, record.sha256))
        assertFalse(guard.hasUnresolvedCrashOrDisconnect(record, engine, "gpu"))
    }

    @Test fun missingTimestampCannotBlockNewDisconnect() {
        val noDate = attempt().copy(processId = 7002, processName = hostName).toJson()
        prefs.edit().putString("host_disconnects", org.json.JSONArray().put(noDate).toString()).commit()
        val lease = remote(7002)
        guard.hostDisconnected(lease)
        assertFalse(prefs.contains("active_attempt"))
        assertTrue(guard.hasUnresolvedCrashOrDisconnect(record, engine, "gpu"))
        addExit(lease, ApplicationExitInfo.REASON_CRASH_NATIVE)
        assertTrue(guard.gpuRequiresCpuFallback(record, engine))
        assertFalse(guard.automaticStartBlocked(record, engine, "gpu"))
    }

    @Test
    fun crashGuardWarmupSkipDoesNotDisarmCooldownDecaysAfter24hAndRemoteAttemptMigratesOnNullExit() {
        clock = 1_750_000_000_000L
        val record = LocalModelRecord(
            id = "litert-guard",
            displayName = "Guard",
            fileName = "guard.litertlm",
            format = LocalModelFormat.LITERT_LM,
            sizeBytes = 1024L,
            sha256 = "c".repeat(64),
        )
        val hostName = "${context.packageName}:litert"

        // 1. Remote KEY_ATTEMPT with null findExit() on restart must migrate into KEY_DISCONNECTS, never get dropped.
        val lostOnRestart = guard.beginAttempt(
            record = record,
            engine = NativeModelEngine.LITERT_LM,
            backend = "gpu",
            phase = "engine-initialize",
            processId = 7701,
            processName = hostName,
        )
        assertEquals(7701, lostOnRestart.snapshot.processId)
        // Reconcile BEFORE ApplicationExitInfo exists -> must migrate into KEY_DISCONNECTS.
        guard.reconcilePendingCrash(context)
        assertFalse(prefs.contains("active_attempt"))
        assertTrue(guard.hasUnresolvedCrashOrDisconnect(record, NativeModelEngine.LITERT_LM, "gpu"))

        // 2. Warmup-skip completion clears KEY_ATTEMPT without superseding the unresolved disconnect or marking hot-verified.
        val reload = guard.beginAttempt(
            record = record,
            engine = NativeModelEngine.LITERT_LM,
            backend = "gpu",
            phase = "warmup-skipped",
            launchKind = NativeLaunchKind.AUTOMATIC,
            processId = 7702,
            processName = hostName,
        )
        guard.finishWarmupSkipped(reload)
        assertFalse(prefs.contains("active_attempt"))
        assertTrue(guard.hasUnresolvedCrashOrDisconnect(record, NativeModelEngine.LITERT_LM, "gpu"))
        val firstTurn = guard.beginTurnAttempt(
            record = record,
            engine = NativeModelEngine.LITERT_LM,
            backend = "gpu",
            phase = "generation",
            processId = 7702,
            processName = hostName,
        )
        assertTrue("First turn after warmup-skip must remain persistently guarded", firstTurn.persistent)
        guard.failed(firstTurn)

        // 3. Delayed ApplicationExitInfo now arrives for PID 7701 -> resolves migrated disconnect into GPU fallback!
        val am = context.getSystemService(ActivityManager::class.java)
        shadowOf(am).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setPid(7701)
                .setProcessName(hostName)
                .setTimestamp(clock + 100L)
                .setDescription("native segfault")
                .build(),
        )
        assertTrue(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LITERT_LM))

        // Record a second crash to trigger automaticStartBlocked.
        val secondCrash = guard.beginAttempt(
            record = record,
            engine = NativeModelEngine.LITERT_LM,
            backend = "gpu",
            phase = "generation",
            processId = 7703,
            processName = hostName,
        )
        shadowOf(am).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setPid(7703)
                .setProcessName(hostName)
                .setTimestamp(clock + 200L)
                .setDescription("native segfault 2")
                .build(),
        )
        guard.hostDisconnected(secondCrash)
        assertTrue(guard.automaticStartBlocked(record, NativeModelEngine.LITERT_LM, "gpu"))

        // 4. Advance clock past 24h cooldown -> both gpuRequiresCpuFallback and automaticStartBlocked decay cleanly.
        clock += NativeModelFailurePolicy.FAILURE_COOLDOWN_MS + 1L
        assertFalse(guard.gpuRequiresCpuFallback(record, NativeModelEngine.LITERT_LM))
        assertFalse(guard.automaticStartBlocked(record, NativeModelEngine.LITERT_LM, "gpu"))
        assertNull(guard.recentAutomaticBlockReason(record, NativeModelEngine.LITERT_LM))
    }
}
