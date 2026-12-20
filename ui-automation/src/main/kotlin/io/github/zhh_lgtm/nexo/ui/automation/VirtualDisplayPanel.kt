package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Surface and controls for a virtual display. The host supplies the live picture and actions. */
@Composable
fun VirtualDisplayPanel(
    expanded: Boolean,
    warning: Boolean,
    warningDescription: String,
    pauseLabel: String,
    stopLabel: String,
    takeoverLabel: String,
    returnLabel: String,
    controlsLabel: String,
    canPause: Boolean,
    canTakeOver: Boolean,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onTakeOver: () -> Unit,
    onReturn: () -> Unit,
    onDragBy: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
    additionalControls: @Composable ColumnScope.() -> Unit = {},
    picture: @Composable () -> Unit,
) {
    var controlsVisible by remember(expanded) { mutableStateOf(false) }
    Column(modifier) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                picture()
                if (controlsVisible && !expanded) {
                    Column(
                        Modifier.align(Alignment.CenterEnd).width(144.dp).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.85f)).verticalScroll(rememberScrollState()),
                    ) {
                        PanelAction(pauseLabel, canPause, onPause, Modifier.fillMaxWidth())
                        PanelAction(stopLabel, true, onStop, Modifier.fillMaxWidth())
                        PanelAction(takeoverLabel, canTakeOver, onTakeOver, Modifier.fillMaxWidth())
                        additionalControls()
                    }
                }
                if (warning) {
                    Box(
                        Modifier.align(Alignment.TopEnd).padding(5.dp).size(10.dp)
                            .background(Color.Red, CircleShape)
                            .semantics { contentDescription = warningDescription },
                    )
                }
            }
            if (!expanded) {
                Column(
                    modifier = Modifier.width(48.dp).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier.size(48.dp)
                            .pointerInput(Unit) {
                                detectDragGestures(onDragEnd = onDragEnd, onDragCancel = onDragEnd) { change, delta ->
                                    change.consume()
                                    onDragBy(delta.x, delta.y)
                                }
                            }
                            .clickable(role = Role.Button) { controlsVisible = !controlsVisible }
                            .semantics { contentDescription = controlsLabel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (controlsVisible) "‹" else "›", color = Color.White, fontSize = 24.sp)
                    }
                }
            }
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth().background(Color.Black).navigationBarsPadding().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                PanelAction(stopLabel, true, onStop, Modifier.weight(1f))
                PanelAction(returnLabel, true, onReturn, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PanelAction(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White.copy(alpha = if (enabled) 1f else 0.45f), fontSize = 12.sp, maxLines = 1)
    }
}
