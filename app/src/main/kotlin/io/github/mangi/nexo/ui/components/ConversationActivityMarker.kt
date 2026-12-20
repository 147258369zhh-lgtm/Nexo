package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

@Immutable
internal data class ConversationActivityEnvironment(
    val today: LocalDate,
    val zone: ZoneId,
    val animateRunning: Boolean,
)

internal val LocalConversationActivityEnvironment = compositionLocalOf {
    ConversationActivityEnvironment(LocalDate.now(), ZoneId.systemDefault(), animateRunning = false)
}

/** One set of event listeners for the pane, with no per-row timers or date polling. */
@Composable
internal fun rememberConversationActivityEnvironment(animationEnabled: Boolean): ConversationActivityEnvironment {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var calendar by remember {
        val zone = ZoneId.systemDefault()
        mutableStateOf(LocalDate.now(zone) to zone)
    }
    var systemAnimationEnabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(context, lifecycle) {
        fun refresh() {
            val zone = ZoneId.systemDefault()
            calendar = LocalDate.now(zone) to zone
            systemAnimationEnabled = ValueAnimator.areAnimatorsEnabled()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = refresh()
        }
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, Context.RECEIVER_NOT_EXPORTED)
        val animationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh()
        }
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, animationObserver,
        )
        val lifecycleObserver = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (resumed) refresh()
        }
        lifecycle.addObserver(lifecycleObserver)
        refresh()
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            context.unregisterReceiver(receiver)
            context.contentResolver.unregisterContentObserver(animationObserver)
        }
    }
    return remember(calendar, animationEnabled, systemAnimationEnabled, resumed) {
        ConversationActivityEnvironment(calendar.first, calendar.second, animationEnabled && systemAnimationEnabled && resumed)
    }
}

@Composable
internal fun ConversationActivityMarker(
    running: Boolean,
    activityAtMillis: Long,
    modifier: Modifier,
    dotRadius: Dp = 3.5.dp,
) {
    val environment = LocalConversationActivityEnvironment.current
    val ageInDays = remember(activityAtMillis, environment.today, environment.zone) {
        if (activityAtMillis <= 0L) null else {
            val activeDay = Instant.ofEpochMilli(activityAtMillis).atZone(environment.zone).toLocalDate()
            (environment.today.toEpochDay() - activeDay.toEpochDay()).coerceAtLeast(0L)
        }
    }
    val color = when {
        running -> Color(0xFF28B36F)
        ageInDays == 0L -> Color(0xFFF19A32)
        ageInDays == 1L || ageInDays == 2L -> Color(0xFFE75C65)
        else -> MiuixTheme.colorScheme.outline.copy(alpha = .62f)
    }
    val foregroundActive = if (running && environment.animateRunning) rememberIsForegroundAnimationActive() else false
    val pulse: State<Float>? = if (foregroundActive) {
        rememberInfiniteTransition(label = "conversation activity").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1_700, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "running glow",
        )
    } else null
    val markerDrawMod = remember(running, color, dotRadius, pulse) {
        Modifier.drawWithCache {
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val radius = dotRadius.toPx().coerceAtLeast(1f)
            val maxGlowRadius = radius * 1.90f
            val glowBrush = if (running) {
                Brush.radialGradient(
                    listOf(color.copy(alpha = 0.15f), Color.Transparent),
                    center = Offset.Zero,
                    radius = maxGlowRadius,
                )
            } else {
                null
            }
            onDrawBehind {
                if (running && glowBrush != null) {
                    // Read the animation in draw, so only the visible active marker redraws each frame.
                    val phase = pulse?.value ?: .35f
                    val glowScale = ((1.65f + phase * .25f) / 1.90f).coerceAtLeast(0.1f)
                    val glowAlpha = ((.10f + phase * .05f) / .15f).coerceIn(0f, 1f)
                    withTransform({
                        translate(left = center.x, top = center.y)
                        scale(scaleX = glowScale, scaleY = glowScale, pivot = Offset.Zero)
                    }) {
                        drawCircle(
                            brush = glowBrush,
                            radius = maxGlowRadius,
                            center = Offset.Zero,
                            alpha = glowAlpha,
                        )
                    }
                }
                drawCircle(color = color, radius = radius, center = center)
            }
        }
    }
    Spacer(modifier.then(markerDrawMod))
}
