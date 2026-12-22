package io.github.zhh_lgtm.nexo.ui.foundation

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.ui.platform.LocalDensity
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
import androidx.lifecycle.compose.rememberLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MotionGate(
    private val parent: MotionGate? = null,
    private val pageActive: State<Boolean>? = null,
) {
    val blockers = mutableStateMapOf<Any, Boolean>()
    val blocked: Boolean by derivedStateOf {
        pageActive?.value == false || parent?.blocked == true || blockers.isNotEmpty()
    }
}

private val LocalGlassQuality = staticCompositionLocalOf<androidx.compose.runtime.State<Float>?> { null }

/** One shared transition per page, read only by draw/effect lambdas. */
@Composable
fun rememberGlassQuality(): State<Float> =
    LocalGlassQuality.current ?: rememberUpdatedState(if (nexoRenderingActive()) 1f else 0f)

@Composable
private fun pageGlassQuality(gate: MotionGate, active: Boolean): State<Float> {
    val quality = remember(gate) {
        androidx.compose.animation.core.Animatable(if (gate.blocked) 0f else 1f)
    }
    LaunchedEffect(gate, active) {
        snapshotFlow { gate.blocked }.collectLatest { blocked ->
            if (!active) quality.snapTo(0f)
            else quality.animateTo(
                if (blocked) 0f else 1f,
                animationSpec = androidx.compose.animation.core.tween(if (blocked) 64 else 160),
            )
        }
    }
    return quality.asState()
}

private val LocalMotionGate = staticCompositionLocalOf<MotionGate?> { null }

internal fun pageMotionActive(state: Lifecycle.State, transitioning: Boolean): Boolean =
    state == Lifecycle.State.RESUMED || (state == Lifecycle.State.STARTED && transitioning)

/** Keep the entry composed and its remembered state intact while covered. */
@Composable
fun NexoPageMotionScope(transitioning: Boolean, content: @Composable () -> Unit) {
    val entry = LocalLifecycleOwner.current
    val state by entry.lifecycle.currentStateFlow.collectAsState()
    val active = pageMotionActive(state, transitioning)
    val host = LocalMotionGate.current
    val pageActive = rememberUpdatedState(active && (host != null || rememberMotionEnvironmentActive()))
    val gate = remember(host, entry) { MotionGate(host, pageActive) }

    // Pause STARTED UI collectors without changing the navigation owner or its ViewModel scope.
    val renderingOwner = rememberLifecycleOwner(
        maxLifecycle = if (active) Lifecycle.State.RESUMED else Lifecycle.State.CREATED,
        parent = entry,
    )
    CompositionLocalProvider(
        LocalMotionGate provides gate,
        LocalGlassQuality provides pageGlassQuality(gate, active),
        LocalLifecycleOwner provides renderingOwner,
        content = content,
    )
}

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
        BlockMotionDuringImeTransition()
        Box(Modifier.nestedScroll(connection)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BlockMotionDuringImeTransition() {
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    // Only publish transitions, never the animated inset at every pixel.
    val transitioning by remember(source, target, ime, density) {
        derivedStateOf {
            val end = target.getBottom(density)
            source.getBottom(density) != end && ime.getBottom(density) != end
        }
    }
    ReportNexoMotionBlock(transitioning)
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
