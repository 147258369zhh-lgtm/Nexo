package io.github.zhh_lgtm.nexo.ui.providers

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.nexoRenderingActive
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class ModelConnectivityStatus { VERIFIED, FAILED, PROBING, UNCHECKED }

private val ConnectivityHealthyGreen = Color(0xFF84CC16)
private val ConnectivityFailedRed = Color(0xFFEF4444)
private val ConnectivityProbingAmber = Color(0xFFF59E0B)

/** Compact circular connectivity status light shared across provider and local model rows. */
@Composable
fun ModelConnectivityDot(
    status: ModelConnectivityStatus,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val dotColor = when (status) {
        ModelConnectivityStatus.VERIFIED -> ConnectivityHealthyGreen
        ModelConnectivityStatus.FAILED -> ConnectivityFailedRed
        ModelConnectivityStatus.PROBING -> ConnectivityProbingAmber
        ModelConnectivityStatus.UNCHECKED -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.28f)
    }
    val pulse = if (status == ModelConnectivityStatus.PROBING && nexoRenderingActive()) {
        val transition = rememberInfiniteTransition(label = "connectivity-dot-pulse")
        val pulseAlpha = transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "dot-alpha",
        )
        Modifier.graphicsLayer { alpha = pulseAlpha.value }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(14.dp)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (status != ModelConnectivityStatus.UNCHECKED) {
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .then(pulse)
                    .background(dotColor.copy(alpha = 0.22f), CircleShape),
            )
        }
        Box(
            modifier = Modifier
                .size(if (status == ModelConnectivityStatus.UNCHECKED) 6.dp else 8.dp)
                .then(pulse)
                .background(dotColor, CircleShape),
        )
    }
}
