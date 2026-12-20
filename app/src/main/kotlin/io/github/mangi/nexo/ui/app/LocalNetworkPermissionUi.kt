package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.model.LOCAL_NETWORK_PERMISSION_ITEM_ID
import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import top.yukonga.miuix.kmp.layout.DialogDefaults
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

internal fun localNetworkPermissionHealthItem(
    context: Context,
    access: LocalNetworkPermission.AccessState = LocalNetworkPermission.accessState(context),
): PermissionHealthItemUi? {
    if (access == LocalNetworkPermission.AccessState.NOT_REQUIRED) return null
    val granted = access == LocalNetworkPermission.AccessState.GRANTED
    return PermissionHealthItemUi(
        id = LOCAL_NETWORK_PERMISSION_ITEM_ID,
        title = context.getString(R.string.permission_local_network_title),
        summary = context.getString(R.string.permission_local_network_summary),
        status = if (granted) PermissionStatusUi.Available else PermissionStatusUi.Missing,
        primaryActionLabel = context.getString(
            if (granted) R.string.state_ui_go_to_settings_1f2998 else R.string.state_ui_to_authorize_762ec4,
        ),
    )
}

@Composable
internal fun rememberLocalNetworkPermissionRequest(onResult: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var showSettingsGuide by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onResult()
        showSettingsGuide = !granted
    }
    if (showSettingsGuide) {
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.permission_local_network_title),
            summary = stringResource(R.string.permission_local_network_denied),
            onDismissRequest = { showSettingsGuide = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.state_ui_go_to_settings_1f2998),
                onCancel = { showSettingsGuide = false },
                onConfirm = {
                    showSettingsGuide = false
                    openLocalNetworkPermissionSettings(context)
                },
            )
        }
    }
    return {
        when (LocalNetworkPermission.accessState(context)) {
            LocalNetworkPermission.AccessState.NOT_REQUIRED -> onResult()
            LocalNetworkPermission.AccessState.GRANTED -> openLocalNetworkPermissionSettings(context)
            LocalNetworkPermission.AccessState.DENIED -> launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
}

private fun openLocalNetworkPermissionSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
        )
    } catch (_: ActivityNotFoundException) {
        NexoNotice.show(context, R.string.permission_local_network_settings_unavailable, NexoNotice.LONG)
    }
}
