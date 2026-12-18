package io.github.mangi.nexo.core

import android.content.Context
import android.content.SharedPreferences
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Main-process live store + lightweight SharedPreferences persistence for official Hook module telemetry.
 * Never depends on Room/SettingsDataStore so UI screens remain compliant with architecture boundaries.
 */
object HookTelemetryStore {
    private const val PREFS_NAME = "nexo_hook_telemetry_v1"

    private val lock = Any()
    @Volatile private var loaded = false
    private val mutableTelemetry = MutableStateFlow<Map<HookModuleId, HookModuleTelemetry>>(emptyMap())
    val telemetryByModule: StateFlow<Map<HookModuleId, HookModuleTelemetry>> = mutableTelemetry.asStateFlow()
    private val listeners = CopyOnWriteArrayList<(Context?, HookModuleTelemetry) -> Unit>()

    fun addListener(listener: (Context?, HookModuleTelemetry) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Context?, HookModuleTelemetry) -> Unit) {
        listeners.remove(listener)
    }

    fun ensureLoaded(context: Context?) {
        if (loaded || context == null) return
        synchronized(lock) {
            if (loaded) return
            val prefs = runCatching {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }.getOrNull()
            if (prefs != null) {
                val restored = linkedMapOf<HookModuleId, HookModuleTelemetry>()
                for (moduleId in HookModuleId.entries) {
                    val raw = prefs.getString(moduleId.wireId, null) ?: continue
                    fromJson(moduleId, raw)?.let { restored[moduleId] = it }
                }
                if (restored.isNotEmpty()) {
                    val merged = restored + mutableTelemetry.value
                    mutableTelemetry.value = merged
                }
            }
            loaded = true
        }
    }

    fun get(moduleId: HookModuleId): HookModuleTelemetry? = mutableTelemetry.value[moduleId]

    fun record(context: Context?, telemetry: HookModuleTelemetry) {
        ensureLoaded(context)
        val merged = synchronized(lock) {
            val previous = mutableTelemetry.value[telemetry.moduleId]
            val combined = mergeTelemetry(previous, telemetry)
            mutableTelemetry.value = mutableTelemetry.value + (telemetry.moduleId to combined)
            combined
        }
        persist(context, merged)
        listeners.forEach { listener -> runCatching { listener(context, merged) } }
    }

    fun clearCircuitLocally(context: Context?, moduleId: HookModuleId, newResetGeneration: Long) {
        ensureLoaded(context)
        val updated = synchronized(lock) {
            val previous = mutableTelemetry.value[moduleId] ?: HookModuleTelemetry(moduleId = moduleId)
            val next = previous.copy(
                circuitOpen = false,
                consecutiveFailures = 0,
                lastErrorType = "",
                resetGeneration = maxOf(previous.resetGeneration, newResetGeneration),
                updatedAtMs = System.currentTimeMillis(),
            )
            mutableTelemetry.value = mutableTelemetry.value + (moduleId to next)
            next
        }
        persist(context, updated)
    }

    fun resetForTest() {
        synchronized(lock) {
            loaded = false
            mutableTelemetry.value = emptyMap()
        }
    }

    private fun mergeTelemetry(
        previous: HookModuleTelemetry?,
        incoming: HookModuleTelemetry,
    ): HookModuleTelemetry {
        if (previous == null) return incoming
        // Preserve installed hook counts when a later breaker-only event omits install counts.
        val preserveCounts = incoming.installedCount == 0 &&
            incoming.missingCount == 0 &&
            incoming.failedCount == 0 &&
            !incoming.installIncompatible &&
            incoming.circuitOpen
        return if (preserveCounts) {
            incoming.copy(
                installedCount = previous.installedCount,
                missingCount = previous.missingCount,
                failedCount = previous.failedCount,
                skippedCount = previous.skippedCount,
            )
        } else {
            incoming
        }
    }

    private fun persist(context: Context?, telemetry: HookModuleTelemetry) {
        val prefs = runCatching {
            context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        runCatching {
            prefs.edit().putString(telemetry.moduleId.wireId, toJson(telemetry).toString()).apply()
        }
    }

    private fun toJson(t: HookModuleTelemetry): JSONObject = JSONObject()
        .put("installed_count", t.installedCount)
        .put("missing_count", t.missingCount)
        .put("failed_count", t.failedCount)
        .put("skipped_count", t.skippedCount)
        .put("circuit_open", t.circuitOpen)
        .put("consecutive_failures", t.consecutiveFailures)
        .put("last_error_type", t.lastErrorType)
        .put("process_name", t.processName)
        .put("pid", t.pid)
        .put("reset_generation", t.resetGeneration)
        .put("updated_at_ms", t.updatedAtMs)
        .put("install_incompatible", t.installIncompatible)
        .put("incompatible_detail", t.incompatibleDetail)

    private fun fromJson(moduleId: HookModuleId, raw: String): HookModuleTelemetry? = runCatching {
        val json = JSONObject(raw)
        HookModuleTelemetry(
            moduleId = moduleId,
            installedCount = json.optInt("installed_count", 0).coerceAtLeast(0),
            missingCount = json.optInt("missing_count", 0).coerceAtLeast(0),
            failedCount = json.optInt("failed_count", 0).coerceAtLeast(0),
            skippedCount = json.optInt("skipped_count", 0).coerceAtLeast(0),
            circuitOpen = json.optBoolean("circuit_open", false),
            consecutiveFailures = json.optInt("consecutive_failures", 0).coerceAtLeast(0),
            lastErrorType = json.optString("last_error_type", ""),
            processName = json.optString("process_name", ""),
            pid = json.optInt("pid", 0).coerceAtLeast(0),
            resetGeneration = json.optLong("reset_generation", 0L).coerceAtLeast(0L),
            updatedAtMs = json.optLong("updated_at_ms", 0L).coerceAtLeast(0L),
            installIncompatible = json.optBoolean("install_incompatible", false),
            incompatibleDetail = json.optString("incompatible_detail", ""),
        )
    }.getOrNull()
}
