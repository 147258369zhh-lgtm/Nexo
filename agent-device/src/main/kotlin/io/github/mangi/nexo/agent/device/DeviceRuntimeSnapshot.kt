package io.github.mangi.nexo.agent.device

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerHealth

/** 只描述当前环境，不将版本号或已授予权限当作真机兼容认证。 */
data class DeviceRuntimeSnapshot(
    val sdkInt: Int,
    val androidRelease: String,
    val manufacturer: String,
    val model: String,
    val systemBuild: String,
    val targetSdkInt: Int,
    val root: RootAccessState,
    val frameworkConnected: Boolean,
    val wirelessAdb: WirelessAdbRuntime.ConnectionSnapshot,
    val privilegedServer: PrivilegedServerHealth = PrivilegedServerHealth(),
)

class DeviceRuntimeReader(
    private val rootState: () -> RootAccessState,
    private val frameworkConnected: () -> Boolean,
    private val wirelessState: (Context) -> WirelessAdbRuntime.ConnectionSnapshot,
    private val privilegedHealth: () -> PrivilegedServerHealth,
) {
    fun canAttemptWirelessAdb(context: Context) = wirelessState(context).canAttempt

    fun capture(context: Context) = DeviceRuntimeSnapshot(
        sdkInt = Build.VERSION.SDK_INT,
        androidRelease = Build.VERSION.RELEASE,
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        systemBuild = Build.DISPLAY,
        targetSdkInt = context.applicationInfo.targetSdkVersion,
        root = rootState(),
        frameworkConnected = frameworkConnected(),
        wirelessAdb = wirelessState(context),
        privilegedServer = privilegedHealth(),
    )
}
