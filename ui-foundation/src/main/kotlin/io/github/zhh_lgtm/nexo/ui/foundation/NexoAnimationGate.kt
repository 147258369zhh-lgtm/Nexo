package io.github.zhh_lgtm.nexo.ui.foundation

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Velocity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MotionGate {
    val blockers = mutableStateMapOf<Any, Boolean>()
    val blocked: Boolean get() = blockers.values.any { it }
}

private val LocalMotionGate = staticCompositionLocalOf<MotionGate?> { null }

/** Shares window, lifecycle and motion state across all renderers in the host. */
@Composable
fun NexoMotionHost(content: @Composable () -> Unit) {
    val gate = remember { MotionGate() }
    val scope = rememberCoroutineScope()
    val scrollToken = remember { Any() }
    val connection = remember(gate, scope) {
        object : NestedScrollConnection {
            var idleJob: Job? = null
            var lastScrollTime = 0L
            fun markScrolling() {
                lastScrollTime = SystemClock.uptimeMillis()
                if (idleJob?.isActive == true) return
                gate.blockers[scrollToken] = true
                idleJob = scope.launch {
                    var remaining = 150L
                    while (remaining > 0) {
                        delay(remaining)
                        remaining = 150L - (SystemClock.uptimeMillis() - lastScrollTime)
                    }
                    gate.blockers.remove(scrollToken)
                }
            }
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available != Offset.Zero) markScrolling()
                return Offset.Zero
            }
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                markScrolling()
                return Velocity.Zero
            }
        }
    }
    val environmentActive = rememberMotionEnvironmentActive()
    CompositionLocalProvider(LocalMotionGate provides gate) {
        ReportNexoMotionBlock(!environmentActive)
        Box(Modifier.nestedScroll(connection)) { content() }
    }
}

/** Read inside the effect builder to skip the lens without rebuilding any surfaces. */
@Composable
fun rememberNexoLensActive(): State<Boolean> {
    val gate = LocalMotionGate.current ?: return rememberUpdatedState(rememberMotionEnvironmentActive())
    return remember(gate) { derivedStateOf { !gate.blocked } }
}

/** Registers an independent blocker for the lifetime of the calling composition. */
@Composable
fun ReportNexoMotionBlock(blocked: Boolean) {
    val gate = LocalMotionGate.current ?: return
    val token = remember(gate) { Any() }
    DisposableEffect(gate, token, blocked) {
        if (blocked) gate.blockers[token] = true else gate.blockers.remove(token)
        onDispose { gate.blockers.remove(token) }
    }
}

@Composable
fun nexoRenderingActive(): Boolean {
    val gate = LocalMotionGate.current
    return if (gate != null) !gate.blocked else rememberMotionEnvironmentActive()
}

@Composable
fun rememberIsForegroundAnimationActive(): Boolean = nexoRenderingActive()

@Composable
private fun rememberMotionEnvironmentActive(): Boolean {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var focused by remember(view) { mutableStateOf(view.hasWindowFocus()) }
    fun animatorEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)
    var enabled by remember(context) { mutableStateOf(animatorEnabled()) }
    DisposableEffect(lifecycleOwner, view, context) {
        val lifecycleObserver = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        val focusObserver = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused = it }
        val scaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = animatorEnabled() }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusObserver)
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scaleObserver,
        )
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focusObserver)
            context.contentResolver.unregisterContentObserver(scaleObserver)
        }
    }
    return foregroundAnimationActive(resumed, enabled) && focused
}

internal fun foregroundAnimationActive(resumed: Boolean, animatorEnabled: Boolean): Boolean =
    resumed && animatorEnabled

/** Visibility and system animation settings for non-focusable overlay windows. */
data class NexoAttachedAnimationState(val visible: Boolean, val animatorEnabled: Boolean)

@Composable
fun rememberNexoAttachedAnimationState(): NexoAttachedAnimationState {
    val context = LocalContext.current
    val view = LocalView.current
    fun visible() = view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE
    fun animatorEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)
    var isVisible by remember(view) { mutableStateOf(visible()) }
    var enabled by remember(context) { mutableStateOf(animatorEnabled()) }
    DisposableEffect(view, context) {
        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener { isVisible = visible() }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                view.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
                isVisible = visible()
            }
            override fun onViewDetachedFromWindow(v: View) {
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
                isVisible = false
            }
        }
        val scaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = animatorEnabled() }
        }
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) view.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scaleObserver,
        )
        isVisible = visible()
        onDispose {
            view.removeOnAttachStateChangeListener(attachListener)
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            context.contentResolver.unregisterContentObserver(scaleObserver)
        }
    }
    return NexoAttachedAnimationState(isVisible, enabled)
}
