package io.github.mangi.nexo.agent.accessibility

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.Process

/** Only a same-UID caller may acquire an endpoint or dispatch a request on it. */
abstract class AccessibilityBinderProvider(
    currentService: () -> AccessibilityServiceEngine?,
    health: () -> AccessibilityConnectionHealth,
) : ContentProvider() {
    private val dispatcher = AccessibilityRpcDispatcher(currentService, health)

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(AccessibilityConnection.DESCRIPTOR)
                return true
            }
            if (code != AccessibilityConnection.TRANSACT_CALL) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(AccessibilityConnection.DESCRIPTOR)
            require(getCallingUid() == Process.myUid()) { "ACCESSIBILITY_BRIDGE_CALLER_DENIED" }
            val raw = data.readString().orEmpty()
            val response = dispatcher.handleRpc(raw, context)
            reply?.writeNoException()
            reply?.writeString(response.toString())
            return true
        }
    }

    override fun onCreate(): Boolean {
        context?.applicationContext?.cacheDir?.let { AccessibilityScreenshotTempStore(it).cleanup() }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        require(Binder.getCallingUid() == Process.myUid()) { "ACCESSIBILITY_BRIDGE_CALLER_DENIED" }
        if (method != AccessibilityConnection.METHOD_GET_BINDER) return Bundle.EMPTY
        return Bundle().apply {
            putBinder(AccessibilityConnection.KEY_BINDER, binder)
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
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
