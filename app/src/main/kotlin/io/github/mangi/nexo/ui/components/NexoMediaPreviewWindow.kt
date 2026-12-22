package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.ApplyDialogWindowGlassBlur
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Shared image/video viewer. Keep media outside of the ordinary settings dialog chrome. */
@Composable
internal fun NexoMediaPreviewWindow(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ApplyDialogWindowGlassBlur()
        NexoGlassWindowHost(inDialogWindow = true) {
            Box(Modifier.fillMaxSize().nexoPageAtmosphere().safeDrawingPadding().padding(8.dp)) { content() }
        }
    }
}
