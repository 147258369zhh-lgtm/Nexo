package io.github.mangi.nexo.core

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Process
import io.github.zhh_lgtm.nexo.kernel.api.HookCircuitBreaker
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import io.github.zhh_lgtm.nexo.kernel.api.OfficialHookModuleRegistry
import java.util.concurrent.Executors

/**
 * Bounded write-only telemetry protocol between hooked processes and Nexo's main process.
 * Strictly whitelists official target packages and never transmits user content.
 */
internal object HookTelemetryProtocol {
    const val AUTHORITY = "io.github.zhh_lgtm.nexo.hook.telemetry"
    val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")
    const val METHOD_REPORT = "report_hook_telemetry"
    const val METHOD_REPORT_AUXILIARY = "report_aux_hook_telemetry"

    const val KEY_OK = "ok"
    const val KEY_CODE = "code"
    const val KEY_MODULE_ID = "module_id"
    const val KEY_SUBSYSTEM_ID = "subsystem_id"
    const val KEY_INSTALLED_COUNT = "installed_count"
    const val KEY_MISSING_COUNT = "missing_count"
    const val KEY_FAILED_COUNT = "failed_count"
    const val KEY_SKIPPED_COUNT = "skipped_count"
    const val KEY_CIRCUIT_OPEN = "circuit_open"
    const val KEY_CONSECUTIVE_FAILURES = "consecutive_failures"
    const val KEY_LAST_ERROR_TYPE = "last_error_type"
    const val KEY_PROCESS_NAME = "process_name"
    const val KEY_PID = "pid"
    const val KEY_RESET_GENERATION = "reset_generation"
    const val KEY_UPDATED_AT_MS = "updated_at_ms"
    const val KEY_INSTALL_INCOMPATIBLE = "install_incompatible"
    const val KEY_INCOMPATIBLE_DETAIL = "incompatible_detail"

    private const val ROOT_UID = 0
    private const val SYSTEM_UID = Process.SYSTEM_UID
    private const val MAX_PROCESS_NAME_LENGTH = 96
    private const val MAX_DETAIL_LENGTH = 160

    private val reportExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nexo-hook-telemetry-tx").apply { isDaemon = true }
    }

    fun isAuthorizedCaller(callingUid: Int, callingPackages: Array<String>?): Boolean {
        if (callingUid == ROOT_UID || callingUid == SYSTEM_UID) return true
        if (callingPackages.isNullOrEmpty()) return false
        return callingPackages.any { pkg ->
            pkg == ModuleConfig.NEXO_PACKAGE || OfficialHookModuleRegistry.isOfficialTargetPackage(pkg)
        }
    }

    fun isAuthorizedAuxiliaryCaller(callingUid: Int, callingPackages: Array<String>?): Boolean {
        if (isAuthorizedCaller(callingUid, callingPackages)) return true
        if (callingPackages.isNullOrEmpty()) return false
        return callingPackages.any { pkg ->
            pkg in AuxiliaryHookSubsystemId.allTargetPackages
        }
    }

    fun encodeAuxiliary(telemetry: AuxiliaryHookBreakerTelemetry): Bundle = Bundle().apply {
        putString(KEY_SUBSYSTEM_ID, telemetry.subsystemId.wireId)
        putBoolean(KEY_CIRCUIT_OPEN, telemetry.circuitOpen)
        putInt(KEY_CONSECUTIVE_FAILURES, telemetry.consecutiveFailures.coerceAtLeast(0))
        putString(KEY_LAST_ERROR_TYPE, sanitizeErrorType(telemetry.lastErrorType))
        putString(KEY_PROCESS_NAME, telemetry.processName.trim().take(MAX_PROCESS_NAME_LENGTH))
        putInt(KEY_PID, telemetry.pid.coerceAtLeast(0))
        putLong(KEY_RESET_GENERATION, telemetry.resetGeneration.coerceAtLeast(0L))
        putLong(KEY_UPDATED_AT_MS, telemetry.updatedAtMs.coerceAtLeast(0L))
    }

    fun decodeAuxiliary(bundle: Bundle?): AuxiliaryHookBreakerTelemetry? {
        if (bundle == null) return null
        val subsystemId = AuxiliaryHookSubsystemId.fromWireId(bundle.getString(KEY_SUBSYSTEM_ID)) ?: return null
        val rawErr = bundle.getString(KEY_LAST_ERROR_TYPE).orEmpty()
        return AuxiliaryHookBreakerTelemetry(
            subsystemId = subsystemId,
            circuitOpen = bundle.getBoolean(KEY_CIRCUIT_OPEN, false),
            consecutiveFailures = bundle.getInt(KEY_CONSECUTIVE_FAILURES, 0).coerceAtLeast(0),
            lastErrorType = if (rawErr.isBlank()) "" else sanitizeErrorType(rawErr),
            processName = bundle.getString(KEY_PROCESS_NAME).orEmpty().trim().take(MAX_PROCESS_NAME_LENGTH),
            pid = bundle.getInt(KEY_PID, 0).coerceAtLeast(0),
            resetGeneration = bundle.getLong(KEY_RESET_GENERATION, 0L).coerceAtLeast(0L),
            updatedAtMs = bundle.getLong(KEY_UPDATED_AT_MS, System.currentTimeMillis()).coerceAtLeast(0L),
        )
    }

    fun encode(telemetry: HookModuleTelemetry): Bundle = Bundle().apply {
        putString(KEY_MODULE_ID, telemetry.moduleId.wireId)
        putInt(KEY_INSTALLED_COUNT, telemetry.installedCount.coerceAtLeast(0))
        putInt(KEY_MISSING_COUNT, telemetry.missingCount.coerceAtLeast(0))
        putInt(KEY_FAILED_COUNT, telemetry.failedCount.coerceAtLeast(0))
        putInt(KEY_SKIPPED_COUNT, telemetry.skippedCount.coerceAtLeast(0))
        putBoolean(KEY_CIRCUIT_OPEN, telemetry.circuitOpen)
        putInt(KEY_CONSECUTIVE_FAILURES, telemetry.consecutiveFailures.coerceAtLeast(0))
        putString(KEY_LAST_ERROR_TYPE, sanitizeErrorType(telemetry.lastErrorType))
        putString(KEY_PROCESS_NAME, telemetry.processName.trim().take(MAX_PROCESS_NAME_LENGTH))
        putInt(KEY_PID, telemetry.pid.coerceAtLeast(0))
        putLong(KEY_RESET_GENERATION, telemetry.resetGeneration.coerceAtLeast(0L))
        putLong(KEY_UPDATED_AT_MS, telemetry.updatedAtMs.coerceAtLeast(0L))
        putBoolean(KEY_INSTALL_INCOMPATIBLE, telemetry.installIncompatible)
        putString(KEY_INCOMPATIBLE_DETAIL, telemetry.incompatibleDetail.trim().take(MAX_DETAIL_LENGTH))
    }

    fun decode(bundle: Bundle?): HookModuleTelemetry? {
        if (bundle == null) return null
        val moduleId = HookModuleId.fromWireId(bundle.getString(KEY_MODULE_ID)) ?: return null
        val rawErr = bundle.getString(KEY_LAST_ERROR_TYPE).orEmpty()
        return HookModuleTelemetry(
            moduleId = moduleId,
            installedCount = bundle.getInt(KEY_INSTALLED_COUNT, 0).coerceAtLeast(0),
            missingCount = bundle.getInt(KEY_MISSING_COUNT, 0).coerceAtLeast(0),
            failedCount = bundle.getInt(KEY_FAILED_COUNT, 0).coerceAtLeast(0),
            skippedCount = bundle.getInt(KEY_SKIPPED_COUNT, 0).coerceAtLeast(0),
            circuitOpen = bundle.getBoolean(KEY_CIRCUIT_OPEN, false),
            consecutiveFailures = bundle.getInt(KEY_CONSECUTIVE_FAILURES, 0).coerceAtLeast(0),
            lastErrorType = if (rawErr.isBlank()) "" else sanitizeErrorType(rawErr),
            processName = bundle.getString(KEY_PROCESS_NAME).orEmpty().trim().take(MAX_PROCESS_NAME_LENGTH),
            pid = bundle.getInt(KEY_PID, 0).coerceAtLeast(0),
            resetGeneration = bundle.getLong(KEY_RESET_GENERATION, 0L).coerceAtLeast(0L),
            updatedAtMs = bundle.getLong(KEY_UPDATED_AT_MS, System.currentTimeMillis()).coerceAtLeast(0L),
            installIncompatible = bundle.getBoolean(KEY_INSTALL_INCOMPATIBLE, false),
            incompatibleDetail = bundle.getString(KEY_INCOMPATIBLE_DETAIL).orEmpty().trim().take(MAX_DETAIL_LENGTH),
        )
    }

    fun sanitizeErrorType(raw: String?): String =
        if (raw.isNullOrBlank()) "" else HookCircuitBreaker.sanitizeErrorType(raw)

    /** Fire-and-forget uplink from a hooked process; silently degrades if restricted. */
    fun reportAsync(context: Context?, telemetry: HookModuleTelemetry) {
        val appContext = context?.applicationContext ?: resolveCurrentApplicationContext() ?: return
        val payload = encode(telemetry)
        runCatching {
            reportExecutor.execute {
                runCatching {
                    appContext.contentResolver.call(CONTENT_URI, METHOD_REPORT, null, payload)
                }
            }
        }
    }

    /** Fire-and-forget uplink for the 11 isolated auxiliary/gesture Hook breakers. */
    fun reportAuxiliaryAsync(context: Context?, telemetry: AuxiliaryHookBreakerTelemetry) {
        val appContext = context?.applicationContext ?: resolveCurrentApplicationContext() ?: return
        val payload = encodeAuxiliary(telemetry)
        runCatching {
            reportExecutor.execute {
                runCatching {
                    appContext.contentResolver.call(CONTENT_URI, METHOD_REPORT_AUXILIARY, null, payload)
                }
            }
        }
    }

    internal fun resolveCurrentApplicationContext(): Context? = runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val app = activityThreadClass.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null) as? Context
        if (app != null) return@runCatching app
        val currentThread = activityThreadClass.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }.invoke(null)
            ?: return@runCatching null
        activityThreadClass.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(currentThread) as? Context
    }.getOrNull()
}
