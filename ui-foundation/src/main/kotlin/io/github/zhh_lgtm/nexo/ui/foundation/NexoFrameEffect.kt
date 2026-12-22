package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/** Pausing drops the clock subscription. A resumed simulation never receives time spent covered. */
@Composable
fun NexoFrameEffect(running: Boolean, onFrame: (deltaNanos: Long) -> Unit) {
    if (!running || !nexoRenderingActive()) return
    val callback = rememberUpdatedState(onFrame)
    LaunchedEffect(Unit) {
        var previous = withFrameNanos { it }
        while (isActive) {
            withFrameNanos { now ->
                callback.value(now - previous)
                previous = now
            }
        }
    }
}
