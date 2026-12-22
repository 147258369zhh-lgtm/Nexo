package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Single mutually-exclusive status state for a conversation row.
 * Eliminates conflicting age-based red/orange dots stacked beside pending badges.
 */
enum class ConversationRowStatus {
    RUNNING,
    NEEDS_ATTENTION,
    IDLE,
}

@Composable
fun ConversationRowStatusDot(
    status: ConversationRowStatus,
    animate: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val dotColor = when (status) {
        ConversationRowStatus.RUNNING -> Color(0xFF22C55E)
        ConversationRowStatus.NEEDS_ATTENTION -> Color(0xFFF59E0B)
        ConversationRowStatus.IDLE -> colors.outline.copy(alpha = 0.24f)
    }
    val description = when (status) {
        ConversationRowStatus.RUNNING -> "任务运行中"
        ConversationRowStatus.NEEDS_ATTENTION -> "等待你的处理"
        ConversationRowStatus.IDLE -> ""
    }
    val shouldPulse = status == ConversationRowStatus.RUNNING && animate && rememberIsForegroundAnimationActive()
    val pulse: State<Float>? = if (shouldPulse) {
        rememberInfiniteTransition(label = "conv-row-status").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1_600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "conv-row-pulse",
        )
    } else null

    val drawMod = remember(status, dotColor, pulse) {
        Modifier.drawWithCache {
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val radius = when (status) {
                ConversationRowStatus.RUNNING -> 3.6.dp.toPx()
                ConversationRowStatus.NEEDS_ATTENTION -> 3.8.dp.toPx()
                ConversationRowStatus.IDLE -> 2.0.dp.toPx()
            }
            val glowRadius = radius * 2.1f
            val glowBrush = if (status != ConversationRowStatus.IDLE) {
                Brush.radialGradient(
                    listOf(dotColor.copy(alpha = 0.24f), Color.Transparent),
                    center = Offset.Zero,
                    radius = glowRadius,
                )
            } else null
            onDrawBehind {
                if (glowBrush != null) {
                    val phase = pulse?.value ?: 0.5f
                    val scale = if (status == ConversationRowStatus.RUNNING) (0.78f + phase * 0.22f) else 0.92f
                    withTransform({
                        translate(left = center.x, top = center.y)
                        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                    }) {
                        drawCircle(brush = glowBrush, radius = glowRadius, center = Offset.Zero)
                    }
                }
                drawCircle(color = dotColor, radius = radius, center = center)
            }
        }
    }
    val semanticMod = if (description.isNotEmpty()) {
        Modifier.semantics { contentDescription = description }
    } else Modifier
    Spacer(modifier.size(width = 16.dp, height = 24.dp).then(semanticMod).then(drawMod))
}
