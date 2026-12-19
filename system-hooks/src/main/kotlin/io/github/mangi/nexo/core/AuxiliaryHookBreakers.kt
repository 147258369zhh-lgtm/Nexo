package io.github.mangi.nexo.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Closed registry of the 11 auxiliary assistant/gesture/system hook subsystems protected by
 * isolated 2-strike circuit breakers in [io.github.mangi.nexo.hook.HookCircuitGuards].
 *
 * Separate from the official 6-module [io.github.zhh_lgtm.nexo.kernel.api.HookModuleId] cards so
 * an exception in any auxiliary subsystem never trips or mislabels an official card while still
 * supporting full telemetry uplink and UI-driven `resetGeneration` recovery without reboot.
 */
enum class AuxiliaryHookSubsystemId(
    val wireId: String,
    val titleZh: String,
    val scopeLabel: String,
    val targetPackages: Set<String>,
) {
    ASSISTANT_LIFECYCLE(
        wireId = "assistant_lifecycle",
        titleZh = "系统默认助理生命周期",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    CONTEXTUAL_SEARCH(
        wireId = "contextual_search",
        titleZh = "系统圈搜桥接",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    POWER_KEY(
        wireId = "power_key",
        titleZh = "ColorOS 电源键助理",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    HYPEROS_POWER_KEY(
        wireId = "hyperos_power_key",
        titleZh = "HyperOS 电源键助理",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    HOTWORD_SCREEN_OFF(
        wireId = "hotword_screen_off",
        titleZh = "息屏语音唤醒自愈",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    HOTWORD_SCREEN_ON(
        wireId = "hotword_screen_on",
        titleZh = "亮屏语音唤醒自愈",
        scopeLabel = "系统框架 (android)",
        targetPackages = setOf("android"),
    ),
    SYSTEM_UI_GESTURE(
        wireId = "system_ui_gesture",
        titleZh = "导航手势条圈搜",
        scopeLabel = "SystemUI",
        targetPackages = setOf(ModuleConfig.SYSTEM_UI_PACKAGE),
    ),
    COLOR_DIRECT(
        wireId = "color_direct",
        titleZh = "ColorOS 双指识屏接管",
        scopeLabel = "ColorDirect",
        targetPackages = setOf(ModuleConfig.COLOR_DIRECT_PACKAGE),
    ),
    GOOGLE_VOICE_COMMAND(
        wireId = "google_voice_command",
        titleZh = "Google 语音指令唤起",
        scopeLabel = "Google App",
        targetPackages = setOf(ModuleConfig.GOOGLE_PACKAGE),
    ),
    GOOGLE_ELIGIBILITY(
        wireId = "google_eligibility",
        titleZh = "Google 助理资格适配",
        scopeLabel = "Google App",
        targetPackages = setOf(ModuleConfig.GOOGLE_PACKAGE),
    ),
    HYPEROS_GESTURE(
        wireId = "hyperos_gesture",
        titleZh = "HyperOS 桌面与手势圈搜",
        scopeLabel = "小米桌面",
        targetPackages = ModuleConfig.XIAOMI_LAUNCHER_PACKAGES,
    ),
    ;

    val resetGenerationPrefKey: String
        get() = "hook_aux_${wireId}_reset_gen"

    companion object {
        val allTargetPackages: Set<String> = entries
            .flatMap { it.targetPackages }
            .toSet()

        fun fromWireId(wireId: String?): AuxiliaryHookSubsystemId? {
            val normalized = wireId?.trim().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull { it.wireId.equals(normalized, ignoreCase = true) }
        }
    }
}

data class AuxiliaryHookBreakerTelemetry(
    val subsystemId: AuxiliaryHookSubsystemId,
    val circuitOpen: Boolean = false,
    val consecutiveFailures: Int = 0,
    val lastErrorType: String = "",
    val processName: String = "",
    val pid: Int = 0,
    val resetGeneration: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/**
 * Main-process live store + lightweight SharedPreferences persistence for the 11 auxiliary
 * hook circuit breakers. Zero Room/SettingsDataStore dependency so UI screens stay compliant.
 */
object AuxiliaryHookTelemetryStore {
    private const val PREFS_NAME = "nexo_aux_hook_telemetry_v1"

    private val lock = Any()
    @Volatile private var loaded = false
    private val mutableTelemetry =
        MutableStateFlow<Map<AuxiliaryHookSubsystemId, AuxiliaryHookBreakerTelemetry>>(emptyMap())
    val telemetryBySubsystem: StateFlow<Map<AuxiliaryHookSubsystemId, AuxiliaryHookBreakerTelemetry>> =
        mutableTelemetry.asStateFlow()

    fun ensureLoaded(context: Context?) {
        if (loaded || context == null) return
        synchronized(lock) {
            if (loaded) return
            val prefs = runCatching {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }.getOrNull()
            if (prefs != null) {
                val restored = linkedMapOf<AuxiliaryHookSubsystemId, AuxiliaryHookBreakerTelemetry>()
                for (id in AuxiliaryHookSubsystemId.entries) {
                    val raw = prefs.getString(id.wireId, null) ?: continue
                    fromJson(id, raw)?.let { restored[id] = it }
                }
                if (restored.isNotEmpty()) {
                    mutableTelemetry.value = restored + mutableTelemetry.value
                }
            }
            loaded = true
        }
    }

    fun get(subsystemId: AuxiliaryHookSubsystemId): AuxiliaryHookBreakerTelemetry? =
        mutableTelemetry.value[subsystemId]

    fun isCircuitOpen(
        telemetry: AuxiliaryHookBreakerTelemetry?,
        currentResetGeneration: Long,
    ): Boolean = telemetry != null &&
        telemetry.circuitOpen &&
        telemetry.resetGeneration >= currentResetGeneration

    fun record(context: Context?, telemetry: AuxiliaryHookBreakerTelemetry) {
        ensureLoaded(context)
        synchronized(lock) {
            mutableTelemetry.value = mutableTelemetry.value + (telemetry.subsystemId to telemetry)
        }
        persist(context, telemetry)
    }

    fun clearCircuitLocally(
        context: Context?,
        subsystemId: AuxiliaryHookSubsystemId,
        newResetGeneration: Long,
    ) {
        ensureLoaded(context)
        val updated = synchronized(lock) {
            val previous = mutableTelemetry.value[subsystemId]
                ?: AuxiliaryHookBreakerTelemetry(subsystemId = subsystemId)
            val next = previous.copy(
                circuitOpen = false,
                consecutiveFailures = 0,
                lastErrorType = "",
                resetGeneration = maxOf(previous.resetGeneration, newResetGeneration),
                updatedAtMs = System.currentTimeMillis(),
            )
            mutableTelemetry.value = mutableTelemetry.value + (subsystemId to next)
            next
        }
        persist(context, updated)
    }

    internal fun resetForTest() {
        synchronized(lock) {
            loaded = false
            mutableTelemetry.value = emptyMap()
        }
    }

    private fun persist(context: Context?, telemetry: AuxiliaryHookBreakerTelemetry) {
        val prefs = runCatching {
            context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        runCatching {
            prefs.edit().putString(telemetry.subsystemId.wireId, toJson(telemetry).toString()).apply()
        }
    }

    private fun toJson(t: AuxiliaryHookBreakerTelemetry): JSONObject = JSONObject()
        .put("circuit_open", t.circuitOpen)
        .put("consecutive_failures", t.consecutiveFailures)
        .put("last_error_type", t.lastErrorType)
        .put("process_name", t.processName)
        .put("pid", t.pid)
        .put("reset_generation", t.resetGeneration)
        .put("updated_at_ms", t.updatedAtMs)

    private fun fromJson(
        subsystemId: AuxiliaryHookSubsystemId,
        raw: String,
    ): AuxiliaryHookBreakerTelemetry? = runCatching {
        val json = JSONObject(raw)
        AuxiliaryHookBreakerTelemetry(
            subsystemId = subsystemId,
            circuitOpen = json.optBoolean("circuit_open", false),
            consecutiveFailures = json.optInt("consecutive_failures", 0).coerceAtLeast(0),
            lastErrorType = json.optString("last_error_type", ""),
            processName = json.optString("process_name", ""),
            pid = json.optInt("pid", 0).coerceAtLeast(0),
            resetGeneration = json.optLong("reset_generation", 0L).coerceAtLeast(0L),
            updatedAtMs = json.optLong("updated_at_ms", 0L).coerceAtLeast(0L),
        )
    }.getOrNull()
}
