package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.CalendarPermissions
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.permission.NexoAndroidPermissionRegistry
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.ui.model.LOCAL_NETWORK_PERMISSION_ITEM_ID
import io.github.mangi.nexo.ui.navigation.AppRoute
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal val RequestedIndividualPermissionsSaver: Saver<Set<String>, Any> =
    listSaver<Set<String>, String>(
        save = { it.toList() },
        restore = { it.toSet() },
    )

@Stable
internal class PermissionItemActionState(
    calendarPermissionRequestedState: MutableState<Boolean> = mutableStateOf(false),
    microphonePermissionRequestedState: MutableState<Boolean> = mutableStateOf(false),
    requestedIndividualPermissionsState: MutableState<Set<String>> = mutableStateOf(emptySet()),
    internal var requestLocalNetworkPermission: () -> Unit = {},
    internal val launchPermissionRequest: (Array<String>) -> Unit = {},
) {
    var calendarPermissionRequested by calendarPermissionRequestedState
    var microphonePermissionRequested by microphonePermissionRequestedState
    var requestedIndividualPermissions by requestedIndividualPermissionsState
}

@Composable
internal fun rememberPermissionItemActionState(
    permissionHealth: PermissionHealthStore,
): PermissionItemActionState {
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest(
        permissionHealth::refreshPermissionHealth,
    )
    val calendarPermissionRequestedState = rememberSaveable { mutableStateOf(false) }
    val microphonePermissionRequestedState = rememberSaveable { mutableStateOf(false) }
    val requestedIndividualPermissionsState = rememberSaveable(
        stateSaver = RequestedIndividualPermissionsSaver,
    ) {
        mutableStateOf(emptySet<String>())
    }
    val permissionRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionHealth.refreshPermissionHealth()
    }
    val state = remember(
        calendarPermissionRequestedState,
        microphonePermissionRequestedState,
        requestedIndividualPermissionsState,
        permissionRequestLauncher,
    ) {
        PermissionItemActionState(
            calendarPermissionRequestedState = calendarPermissionRequestedState,
            microphonePermissionRequestedState = microphonePermissionRequestedState,
            requestedIndividualPermissionsState = requestedIndividualPermissionsState,
            launchPermissionRequest = permissionRequestLauncher::launch,
        )
    }
    state.requestLocalNetworkPermission = requestLocalNetworkPermission
    return state
}

internal fun dispatchPermissionItemAction(
    itemId: String,
    context: Context,
    uiScope: CoroutineScope,
    permissionHealth: PermissionHealthStore,
    actionState: PermissionItemActionState,
    pushRoute: (AppRoute) -> Unit,
) {
    val appDetailsIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        "package:${context.packageName}".toUri(),
    )
    when (itemId) {
        LOCAL_NETWORK_PERMISSION_ITEM_ID -> actionState.requestLocalNetworkPermission()
        "calendar" -> {
            val missing = CalendarPermissions.requested.filter {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                permissionHealth.refreshPermissionHealth()
            } else if (
                actionState.calendarPermissionRequested &&
                missing.none { (context as? Activity)?.shouldShowRequestPermissionRationale(it) == true }
            ) {
                openFirstAvailableSettings(context, listOf(appDetailsIntent))
            } else {
                actionState.calendarPermissionRequested = true
                actionState.launchPermissionRequest(missing.toTypedArray())
            }
        }
        "notification_policy" -> openFirstAvailableSettings(
            context,
            listOf(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                appDetailsIntent,
            ),
        )
        "accessibility" -> {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        NexoAndroidPermissionRegistry.RUNTIME_EXTENDED_ID -> {
            val missing = NexoAndroidPermissionRegistry.missingRuntimePermissions(context)
            if (missing.isEmpty()) {
                openFirstAvailableSettings(context, listOf(appDetailsIntent))
            } else {
                actionState.launchPermissionRequest(missing.toTypedArray())
            }
        }
        "write_settings" -> openFirstAvailableSettings(
            context,
            listOf(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, "package:${context.packageName}".toUri()),
                appDetailsIntent,
            ),
        )
        "exact_alarm" -> openFirstAvailableSettings(
            context,
            listOf(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri()),
                appDetailsIntent,
            ),
        )
        "all_files" -> openFirstAvailableSettings(
            context,
            listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:${context.packageName}".toUri()),
                appDetailsIntent,
            ),
        )
        "microphone" -> {
            val microphoneGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val canRequestAgain = (context as? Activity)?.shouldShowRequestPermissionRationale(
                Manifest.permission.RECORD_AUDIO,
            ) == true
            if (microphoneGranted || (actionState.microphonePermissionRequested && !canRequestAgain)) {
                openFirstAvailableSettings(context, listOf(appDetailsIntent))
            } else {
                actionState.microphonePermissionRequested = true
                actionState.launchPermissionRequest(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
        }
        "overlay" -> {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        "package:${context.packageName}".toUri(),
                    ),
                )
            }
        }
        "background" -> {
            uiScope.launch {
                openBackgroundPermissionSettings(context)
            }
        }
        "app_list" -> {
            runCatching {
                context.startActivity(appDetailsIntent)
            }
        }
        "location" -> {
            when (DeviceLocationProvider.accessState(context)) {
                DeviceLocationProvider.AccessState.DENIED -> {
                    actionState.launchPermissionRequest(
                        arrayOf(
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                        ),
                    )
                }
                DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> {
                    runCatching {
                        context.startActivity(appDetailsIntent)
                    }
                }
                DeviceLocationProvider.AccessState.DISABLED -> {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                }
                DeviceLocationProvider.AccessState.AVAILABLE -> {
                    permissionHealth.refreshPermissionHealth()
                }
            }
        }
        "notification_history" -> {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        "usage_access" -> {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }
        "notifications", "live_updates" -> {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
        "root" -> pushRoute(AppRoute.SystemEnhance)
        else -> {
            if (itemId.startsWith(NexoAndroidPermissionRegistry.INDIVIDUAL_PERMISSION_PREFIX)) {
                val perm = itemId.removePrefix(NexoAndroidPermissionRegistry.INDIVIDUAL_PERMISSION_PREFIX)
                val isGranted = NexoAndroidPermissionRegistry.isGranted(context, perm)
                val canShowRationale = (context as? Activity)?.shouldShowRequestPermissionRationale(perm) == true
                if (isGranted || (perm in actionState.requestedIndividualPermissions && !canShowRationale)) {
                    openFirstAvailableSettings(context, listOf(appDetailsIntent))
                } else {
                    actionState.requestedIndividualPermissions = actionState.requestedIndividualPermissions + perm
                    actionState.launchPermissionRequest(arrayOf(perm))
                }
            }
        }
    }
}

internal fun colorOsBackgroundSettingsCommand(context: Context): String =
    "am start --user ${DeviceToolContract.appUserId(context)} -n " +
        "com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerControlActivity " +
        "--es title Nexo --es pkgName ${DeviceToolContract.quote(context.packageName)} --es drainType APP"

internal suspend fun openBackgroundPermissionSettings(context: Context) {
    val colorOs = Build.MANUFACTURER.lowercase(Locale.ROOT) in setOf("oppo", "realme", "oneplus")
    val opened = if (RootAccess.isGranted && colorOs) {
        runInterruptible(Dispatchers.IO) {
            BoundedRootCommandExecutor(AndroidAgentLogger).use { executor ->
                val result = executor.execute(colorOsBackgroundSettingsCommand(context))
                // am 可能以 exit 0 返回 Error；不能把这类结果当作打开成功。
                backgroundSettingsOpened(result)
            }
        }
    } else false
    if (opened) return
    withContext(Dispatchers.Main) {
        val fallbackOpened = openFirstAvailableSettings(
            context,
            listOf(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
            ),
        )
        if (!fallbackOpened) NexoNotice.show(context, R.string.compat_settings_unavailable, NexoNotice.LONG)
    }
}

internal fun backgroundSettingsOpened(result: BoundedRootCommandExecutor.Result): Boolean =
    result.ok && !Regex("(?im)^\\s*(error|exception|securityexception)[: ]")
        .containsMatchIn(result.stdout + "\n" + result.stderr)

internal fun openFirstAvailableSettings(context: Context, intents: List<Intent>): Boolean =
    intents.any { intent ->
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
