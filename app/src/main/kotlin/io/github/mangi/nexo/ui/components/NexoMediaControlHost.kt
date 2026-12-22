package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.components.ChatMediaPill
import io.github.mangi.nexo.ui.components.ChatPlaybackControls
import io.github.mangi.nexo.ui.components.ChatAudioPlayerBar

private object AppMediaStyle : MediaControlStyle {
    @Composable override fun pressScale(modifier: Modifier, interaction: MutableInteractionSource, enabled: Boolean, scale: Float, label: String) =
        modifier.nexoPressScale(interaction, enabled, scale, label)
    @Composable override fun controlSurface(radius: Dp, selected: Boolean, pressed: Boolean) =
        Modifier.nexoControlSurface(cornerRadius = radius, elevated = false, selected = selected, pressed = pressed)
    @Composable override fun Dialog(show: Boolean, title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        NexoWindowDialog(show = show, title = title, onDismissRequest = onDismissRequest, content = content)
    }
    @Composable override fun IconButton(onClick: () -> Unit, enabled: Boolean, content: @Composable () -> Unit) {
        NexoIconButton(onClick = onClick, enabled = enabled, minWidth = 32.dp, minHeight = 32.dp, content = content)
    }
}

@Composable
internal fun NexoMediaPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, iconOnly: Boolean = false, enabled: Boolean = true, selected: Boolean = false) {
    CompositionLocalProvider(LocalMediaStyle provides AppMediaStyle) {
        ChatMediaPill(label, onClick, modifier, icon, iconOnly, enabled, selected)
    }
}

@Composable
internal fun NexoPlaybackControls(playback: NexoMediaPlayback, checking: Boolean, onPlayPause: () -> Unit, modifier: Modifier = Modifier, onFullscreen: (() -> Unit)? = null, onSave: (() -> Unit)? = null, onShare: (() -> Unit)? = null, saving: Boolean = false, playEnabled: Boolean = true) {
    CompositionLocalProvider(LocalMediaStyle provides AppMediaStyle) {
        ChatPlaybackControls(playback, checking, onPlayPause, modifier, onFullscreen, onSave, onShare, saving, playEnabled)
    }
}

@Composable
internal fun NexoAudioPlayerBar(label: String, playback: NexoMediaPlayback, checking: Boolean, onPlayPause: () -> Unit, onSave: (() -> Unit)? = null, onShare: (() -> Unit)? = null, saving: Boolean = false, modifier: Modifier = Modifier) {
    CompositionLocalProvider(LocalMediaStyle provides AppMediaStyle) {
        ChatAudioPlayerBar(label, playback, checking, onPlayPause, onSave, onShare, saving, modifier)
    }
}
