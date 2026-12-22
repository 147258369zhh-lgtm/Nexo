package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

interface MediaPlayback {
    val playing: Boolean
    val playRequested: Boolean
    val loading: Boolean
    val ready: Boolean
    val seekable: Boolean
    val duration: Long
    val position: Long
    val buffered: Long
    val speed: Float
    val muted: Boolean
    fun seek(value: Long)
    fun skip(delta: Long)
    fun selectSpeed(value: Float)
    fun toggleMute()
}

interface MediaControlStyle {
    @Composable fun pressScale(modifier: Modifier, interaction: MutableInteractionSource, enabled: Boolean, scale: Float, label: String): Modifier
    @Composable fun controlSurface(radius: Dp, selected: Boolean, pressed: Boolean): Modifier
    @Composable fun Dialog(show: Boolean, title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit)
    @Composable fun IconButton(onClick: () -> Unit, enabled: Boolean, content: @Composable () -> Unit)
}

val LocalMediaStyle = staticCompositionLocalOf<MediaControlStyle> { error("Media control style is required") }
