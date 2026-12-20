package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

const val ASSISTANT_EDGE_ARRIVAL_MS = 220L

/** The host supplies theme colors and owns speech state and actions. */
@Composable
fun AssistantWakeSurface(
    active: Boolean,
    glowActive: Boolean,
    speaking: Boolean,
    listening: Boolean,
    level: () -> Float,
    waveform: () -> FloatArray,
    background: Color,
    foreground: Color,
    outline: Color,
    onEntranceFinished: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val entrance = remember { Animatable(0f) }
    val finished by rememberUpdatedState(onEntranceFinished)
    LaunchedEffect(Unit) {
        entrance.animateTo(1f, tween(ASSISTANT_EDGE_ARRIVAL_MS.toInt(), easing = FastOutSlowInEasing))
        finished()
    }
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val progress = entrance.value
            if (progress < 1f || glowActive) {
                val energy = if (glowActive) level().coerceIn(0f, 1f) else 0f
                val inset = 2.dp.toPx()
                val radius = view.rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)
                    ?.radius?.toFloat()?.minus(inset)?.coerceAtLeast(0f) ?: 28.dp.toPx()
                drawRoundRect(
                    brush = Brush.sweepGradient(
                        0f to Color.Transparent,
                        0.18f to foreground.copy(alpha = 0.28f + energy * 0.18f),
                        0.38f to outline.copy(alpha = 0.65f),
                        0.60f to Color.Transparent,
                        1f to Color.Transparent,
                        center = Offset(size.width * (0.5f + (1f - progress) * 0.5f), size.height * 0.5f),
                    ),
                    topLeft = Offset(inset, inset),
                    size = Size((size.width - inset * 2).coerceAtLeast(0f), (size.height - inset * 2).coerceAtLeast(0f)),
                    cornerRadius = CornerRadius(radius),
                    alpha = if (glowActive) 1f else 1f - progress,
                    style = Stroke(width = (2f + energy * 2f).dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
        if (active) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom))
                    .padding(start = 24.dp, end = 24.dp, bottom = 86.dp)
                    .height(48.dp)
                    .background(background, RoundedCornerShape(24.dp))
                    .border(1.dp, outline, RoundedCornerShape(24.dp))
                    .clickable(role = Role.Button, onClick = onClick)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Canvas(Modifier.size(width = 28.dp, height = 20.dp)) {
                    val energy = level().coerceIn(0f, 1f)
                    val samples = waveform()
                    repeat(5) { index ->
                        val sample = if (samples.isEmpty()) 0f else abs(samples[index * (samples.size - 1) / 4]).coerceIn(0f, 1f)
                        val barHeight = size.height * (0.18f + 0.72f * maxOf(energy, sample))
                        val x = size.width * (index + 0.5f) / 5f
                        drawLine(foreground, Offset(x, (size.height - barHeight) / 2f), Offset(x, (size.height + barHeight) / 2f), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
                Spacer(Modifier.size(10.dp))
                NexoSingleLineText(
                    text = when { speaking -> "正在朗读"; listening -> "正在聆听"; else -> "语音助手" },
                    style = TextStyle(color = foreground, fontSize = 14.sp),
                )
            }
        }
    }
}
