package io.github.mangi.nexo.agent.accessibility

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.view.Surface

/**
 * 向 system_server 暴露最小连接状态，不返回节点、窗口或用户内容。
 */
abstract class AccessibilityHealthProvider(
    private val recovery: () -> RootAccessibilityRecoveryCoordinator,
    private val consumeSurface: (String) -> Surface?,
    private val available: (Context?) -> Boolean,
) : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (method == AccessibilityRecoveryCommandMain.CONTROL_METHOD) {
            if (callingUid != Process.ROOT_UID || extras?.getInt("version", -1) != 1) return Bundle.EMPTY
            val phase = extras.getString("phase")
            if (phase !in setOf("check", "begin", "restore", "complete")) return Bundle.EMPTY
            return recovery().helper.control(requireNotNull(context), arg.orEmpty(), requireNotNull(phase))
        }
        if (
            (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) &&
            method == AccessibilityProtectionProtocol.VIRTUAL_DISPLAY_SURFACE_METHOD &&
            AccessibilityProtectionProtocol.hasSupportedVersion(extras)
        ) {
            val token = extras?.getString(AccessibilityProtectionProtocol.EXTRA_SURFACE_TOKEN).orEmpty()
            val surface = consumeSurface(token)
            return Bundle().apply {
                putInt(AccessibilityProtectionProtocol.EXTRA_PROTOCOL_VERSION, AccessibilityProtectionProtocol.VERSION)
                if (surface != null) {
                    putParcelable(AccessibilityProtectionProtocol.EXTRA_SURFACE, surface)
                }
            }
        }
        if (
            callingUid != Process.SYSTEM_UID ||
            method != AccessibilityProtectionProtocol.HEALTH_METHOD ||
            !AccessibilityProtectionProtocol.hasSupportedVersion(extras)
        ) {
            return AccessibilityProtectionProtocol.healthResult(
                AccessibilityProtectionProtocol.HEALTH_STATUS_REJECTED,
            )
        }
        return AccessibilityProtectionProtocol.healthResult(
            if (available(context)) {
                AccessibilityProtectionProtocol.HEALTH_STATUS_CONNECTED
            } else {
                AccessibilityProtectionProtocol.HEALTH_STATUS_DISCONNECTED
            },
        )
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
}
