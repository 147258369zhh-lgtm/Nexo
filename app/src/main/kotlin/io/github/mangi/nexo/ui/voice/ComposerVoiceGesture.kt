package io.github.mangi.nexo.ui.voice

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.agent.voice.ComposerVoiceCapture
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import io.github.mangi.nexo.ui.components.LocalNexoRootBackdrop
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

internal class ComposerVoiceGestureState {
    var capture by mutableStateOf<ComposerVoiceCapture?>(null)
    var transcribing by mutableStateOf(false)
}

@Composable
internal fun Modifier.composerVoiceGesture(
    onTap: () -> Unit,
    onPressed: (Boolean) -> Unit,
    onStart: () -> Boolean,
    onRelease: () -> Unit,
    onCancel: () -> Unit,
): Modifier {
    val context = LocalContext.current
    val permission = rememberSpeechPermission {
        NexoNotice.show(context, "再按住新建会话开始录音", NexoNotice.SHORT)
    }
    val tap by rememberUpdatedState(onTap)
    val pressed by rememberUpdatedState(onPressed)
    val start by rememberUpdatedState(onStart)
    val release by rememberUpdatedState(onRelease)
    val cancel by rememberUpdatedState(onCancel)
    val requestPermission by rememberUpdatedState(permission)
    return pointerInput(context) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            pressed(true)
            var holding = false
            try {
                // Dragging away before the long-press never starts the microphone.
                val endedEarly = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.any { it.id != down.id && it.pressed } || change.isConsumed ||
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                        if (!change.pressed) {
                            change.consume()
                            tap()
                            break
                        }
                    }
                    true
                }
                if (endedEarly != null) return@awaitEachGesture
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermission()
                    return@awaitEachGesture
                }
                holding = start()
                if (!holding) return@awaitEachGesture
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (event.changes.any { it.id != down.id && it.pressed } || change.isConsumed) break
                    change.consume()
                    if (!change.pressed) {
                        holding = false
                        release()
                        break
                    }
                }
            } finally {
                pressed(false)
                if (holding) cancel()
            }
        }
    }
}

@Composable
internal fun ComposerVoiceDropOverlay(
    state: ComposerVoiceGestureState,
    risePx: Float,
) {
    val capture = state.capture
    val transcribing = state.transcribing
    if (capture == null && !transcribing) return
    val density = LocalDensity.current
    val level = capture?.level?.collectAsStateWithLifecycle()
    val topInset = 72.dp
    val rise = with(density) { risePx.toDp() }
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, with(density) { (17.5.dp - rise - topInset).roundToPx() }),
        properties = PopupProperties(
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            dismissOnBackPress = false, dismissOnClickOutside = false,
        ),
    ) {
        // Popup runs in an isolated PopupWindow: do not sample MainActivity's LayerBackdrop across windows.
        CompositionLocalProvider(
            LocalNexoRootBackdrop provides null,
            LocalNexoBackdrop provides null,
        ) {
        Box(Modifier.size(width = 232.dp, height = topInset + rise + 28.dp)) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = topInset - 50.dp)
                    .nexoGlassSurface(
                        cornerRadius = 26.dp,
                        accent = accent,
                        elevated = true,
                        selected = false,
                        shadowElevation = 6.dp,
                        backdrop = null,
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier.size(64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ComposerVoiceOrb(
                        active = true,
                        level = { level?.value ?: 0f },
                        emphasis = { 0.25f },
                        modifier = Modifier.size(64.dp),
                    )
                }
                NexoFluidSpectrumWave(
                    active = !transcribing,
                    level = { level?.value ?: 0f },
                    modifier = Modifier.size(width = 116.dp, height = 16.dp),
                    barCount = 15,
                    primaryColor = accent,
                    secondaryColor = Color(0xFFA855F7),
                )
                Text(
                    text = when {
                        transcribing -> "正在转写语音…"
                        else -> "正在录音"
                    },
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    ),
                    color = colors.onSurface,
                )
            }
        }
        }
    }
}
