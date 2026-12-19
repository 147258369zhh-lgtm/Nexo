package io.github.mangi.nexo.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Locked-down write-only telemetry receiver running in Nexo's main process (zero new android:process).
 *
 * Accepts bounded health reports strictly from ROOT/SYSTEM_UID or official built-in Hook target packages.
 */
class NexoHookTelemetryProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let {
            HookTelemetryStore.ensureLoaded(it)
            AuxiliaryHookTelemetryStore.ensureLoaded(it)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = callerUidOverrideForTest?.invoke() ?: Binder.getCallingUid()
        val packages = callerPackagesOverrideForTest?.invoke(uid)
            ?: runCatching { context?.packageManager?.getPackagesForUid(uid) }.getOrNull()
        return when (method) {
            HookTelemetryProtocol.METHOD_REPORT -> {
                if (!HookTelemetryProtocol.isAuthorizedCaller(uid, packages)) {
                    return errorBundle("CALLER_REJECTED")
                }
                val telemetry = HookTelemetryProtocol.decode(extras)
                    ?: return errorBundle("INVALID_MODULE")
                HookTelemetryStore.record(context, telemetry)
                Bundle().apply {
                    putBoolean(HookTelemetryProtocol.KEY_OK, true)
                    putString(HookTelemetryProtocol.KEY_MODULE_ID, telemetry.moduleId.wireId)
                }
            }

            HookTelemetryProtocol.METHOD_REPORT_AUXILIARY -> {
                if (!HookTelemetryProtocol.isAuthorizedAuxiliaryCaller(uid, packages)) {
                    return errorBundle("CALLER_REJECTED")
                }
                val telemetry = HookTelemetryProtocol.decodeAuxiliary(extras)
                    ?: return errorBundle("INVALID_SUBSYSTEM")
                AuxiliaryHookTelemetryStore.record(context, telemetry)
                Bundle().apply {
                    putBoolean(HookTelemetryProtocol.KEY_OK, true)
                    putString(HookTelemetryProtocol.KEY_SUBSYSTEM_ID, telemetry.subsystemId.wireId)
                }
            }

            else -> errorBundle("UNKNOWN_METHOD")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private fun errorBundle(code: String): Bundle = Bundle().apply {
        putBoolean(HookTelemetryProtocol.KEY_OK, false)
        putString(HookTelemetryProtocol.KEY_CODE, code)
    }

    companion object {
        @Volatile
        internal var callerUidOverrideForTest: (() -> Int)? = null

        @Volatile
        internal var callerPackagesOverrideForTest: ((Int) -> Array<String>?)? = null
    }
}
