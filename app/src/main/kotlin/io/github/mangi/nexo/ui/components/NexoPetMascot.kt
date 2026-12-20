package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.nexoRenderingActive
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoAttachedAnimationState
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.widget.ImageView
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Eight expressive states of the Nexo Liquid-Glass-Tail Pet Mascot.
 * Backed by transparent looping Animated WebP assets under `assets/pet/`.
 */
enum class NexoPetMood(
    val assetName: String,
    @DrawableRes val fallbackDrawableRes: Int,
) {
    IDLE("pet_idle.webp", R.drawable.pet_avatar_idle),
    WORKING("pet_working.webp", R.drawable.pet_avatar_working),
    THINKING("pet_thinking.webp", R.drawable.pet_avatar_idle),
    SUCCESS("pet_success.webp", R.drawable.pet_avatar_idle),
    APPROVAL("pet_approval.webp", R.drawable.pet_avatar_approval),
    SLEEPING("pet_sleeping.webp", R.drawable.pet_avatar_idle),
    LISTENING("pet_listening.webp", R.drawable.pet_avatar_idle),
    ERROR("pet_error.webp", R.drawable.pet_avatar_error);

    val assetPath: String get() = "pet/$assetName"
}

@Immutable
data class NexoPetPreferences(
    val enabled: Boolean = true,
    val inCapsule: Boolean = true,
    val inVirtualDisplay: Boolean = true,
    val inNotifications: Boolean = true,
    val inDialogs: Boolean = true,
) {
    val showInCapsule: Boolean get() = enabled && inCapsule
    val showInVirtualDisplay: Boolean get() = enabled && inVirtualDisplay
    val showInNotifications: Boolean get() = enabled && inNotifications
    val showInDialogs: Boolean get() = enabled && inDialogs

    companion object {
        fun from(settings: AppearanceSettings): NexoPetPreferences = NexoPetPreferences(
            enabled = settings.petMascotEnabled,
            inCapsule = settings.petInCapsule,
            inVirtualDisplay = settings.petInVirtualDisplay,
            inNotifications = settings.petInNotifications,
            inDialogs = settings.petInDialogs,
        )
    }
}

/**
 * Clean bridge for reading Pet Mascot placement switches from Compose UI and overlay factories.
 */
object NexoPetPreferencesBridge {
    @Composable
    fun current(): NexoPetPreferences = NexoPetPreferences.from(LocalAppearanceSettings.current)

    fun snapshotOrDefault(): NexoPetPreferences =
        runCatching { AppearanceSettingsRepository.startupSnapshot() }
            .getOrNull()
            ?.let(NexoPetPreferences::from)
            ?: NexoPetPreferences()
}

/**
 * Renders the transparent Animated WebP Nexo Pet Mascot with:
 * - Android 9+ hardware/software friendly [ImageDecoder] + [AnimatedImageDrawable] playback
 * - Automatic pause on `ON_PAUSE` / `ON_STOP` and resume on `ON_START` / `ON_RESUME`
 * - Smooth spring crossfade when switching [mood]
 * - Crisp static PNG/Bitmap fallback on older APIs, preview mode, or while decoding
 */
@Composable
fun NexoPetMascot(
    mood: NexoPetMood,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    alwaysAnimateWhenAttached: Boolean = false,
) {
    val inspectionMode = LocalInspectionMode.current
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        // Keep the same drawable owner while scrolling. Queue mood changes until rendering resumes.
        val attachedState = if (alwaysAnimateWhenAttached && !inspectionMode) rememberNexoAttachedAnimationState() else null
        val active = inspectionMode || (attachedState?.visible ?: nexoRenderingActive())
        val shouldAnimate = active && (attachedState?.animatorEnabled ?: true)
        var displayedMood by remember { mutableStateOf(mood) }
        if (active && displayedMood != mood) {
            androidx.compose.runtime.SideEffect { displayedMood = mood }
        }
        val frame: @Composable (NexoPetMood) -> Unit = { targetMood ->
            if (inspectionMode) {
                Image(
                    painter = painterResource(targetMood.fallbackDrawableRes),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                NexoPetAnimatedFrame(
                    mood = targetMood,
                    size = size,
                    contentDescription = contentDescription,
                    shouldAnimate = shouldAnimate,
                )
            }
        }
        AnimatedContent(
            targetState = displayedMood,
            transitionSpec = {
                (fadeIn(spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)) +
                    scaleIn(
                        initialScale = 0.90f,
                        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
                    )) togetherWith
                    (fadeOut(tween(150)) + scaleOut(targetScale = 0.94f, animationSpec = tween(150)))
            },
            label = "nexo_pet_mood_crossfade",
        ) { targetMood ->
            frame(targetMood)
        }
    }
}

/**
 * Cohesive circular frosted glass medallion framing [NexoPetMascot] with a mood-matched
 * luminous radial glow and delicate 1dp border, adaptive across Light and Dark surfaces.
 */
@Composable
fun NexoPetAvatarBadge(
    mood: NexoPetMood,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    alwaysAnimateWhenAttached: Boolean = false,
    accentOverride: Color? = null,
) {
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val moodAccent = accentOverride ?: when (mood) {
        NexoPetMood.WORKING -> Color(0xFF3482FF)
        NexoPetMood.THINKING -> Color(0xFF5B7CFA)
        NexoPetMood.APPROVAL -> Color(0xFFF59E0B)
        NexoPetMood.ERROR -> Color(0xFFE53935)
        NexoPetMood.IDLE, NexoPetMood.SUCCESS -> Color(0xFF10B981)
        NexoPetMood.LISTENING, NexoPetMood.SLEEPING -> Color(0xFF7C6CF6)
    }
    val lightOuter = when (mood) {
        NexoPetMood.WORKING -> Color(0xFFCDE4FF)
        NexoPetMood.THINKING -> Color(0xFFD5E1FF)
        NexoPetMood.APPROVAL -> Color(0xFFFFE4BA)
        NexoPetMood.ERROR -> Color(0xFFFFD3DC)
        NexoPetMood.IDLE, NexoPetMood.SUCCESS -> Color(0xFFCBEFD9)
        NexoPetMood.LISTENING, NexoPetMood.SLEEPING -> Color(0xFFE1DCFF)
    }
    val backdropBrush = remember(isDark, moodAccent, lightOuter) {
        if (isDark) {
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to moodAccent.copy(alpha = 0.34f),
                    0.55f to Color(0xFF232C3E).copy(alpha = 0.90f),
                    1.0f to Color(0xFF1A2130).copy(alpha = 0.96f),
                ),
            )
        } else {
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFFFFFFFF),
                    0.46f to lightOuter.copy(alpha = 0.62f),
                    1.0f to lightOuter.copy(alpha = 0.94f),
                ),
            )
        }
    }
    val borderBrush = remember(isDark, moodAccent) {
        Brush.verticalGradient(
            colors = if (isDark) {
                listOf(
                    Color.White.copy(alpha = 0.34f),
                    moodAccent.copy(alpha = 0.48f),
                )
            } else {
                listOf(
                    Color.White.copy(alpha = 0.94f),
                    moodAccent.copy(alpha = 0.34f),
                )
            },
        )
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(backdropBrush, CircleShape)
            .border(width = 1.dp, brush = borderBrush, shape = CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        NexoPetMascot(
            mood = mood,
            size = size * 0.94f,
            contentDescription = contentDescription,
            alwaysAnimateWhenAttached = alwaysAnimateWhenAttached,
        )
    }
}

/**
 * Process-wide in-memory cache for the 8 pet WebP byte payloads (~1.39 MB total) and fallback bitmaps.
 * All AssetManager reads and ImageDecoder/BitmapFactory decodes run strictly on [Dispatchers.IO].
 */
private object NexoPetAssetCache {
    private val rawWebpBytes = ConcurrentHashMap<String, ByteArray>()
    private val fallbackBitmaps = ConcurrentHashMap<String, Bitmap>()

    fun peekFallbackBitmap(assetPath: String): Bitmap? = fallbackBitmaps[assetPath]

    suspend fun loadBytes(appContext: Context, assetPath: String): ByteArray? {
        rawWebpBytes[assetPath]?.let { return it }
        return withContext(Dispatchers.IO) {
            rawWebpBytes[assetPath]?.let { return@withContext it }
            runCatching {
                appContext.assets.open(assetPath).use { it.readBytes() }
            }.getOrNull()?.also { loaded ->
                rawWebpBytes.putIfAbsent(assetPath, loaded)
            }
        }
    }

    suspend fun decodeAnimatedDrawable(
        appContext: Context,
        assetPath: String,
        targetPx: Int,
    ): Drawable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val bytes = loadBytes(appContext, assetPath) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSize(targetPx, targetPx)
                }.also { drawable ->
                    if (drawable is AnimatedImageDrawable) {
                        drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    }
                }
            }.getOrNull()
        }
    }

    suspend fun decodeFallbackBitmap(
        appContext: Context,
        assetPath: String,
    ): Bitmap? {
        fallbackBitmaps[assetPath]?.let { return it }
        val bytes = loadBytes(appContext, assetPath) ?: return null
        return withContext(Dispatchers.IO) {
            fallbackBitmaps[assetPath]?.let { return@withContext it }
            runCatching {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()?.also { decoded ->
                fallbackBitmaps.putIfAbsent(assetPath, decoded)
            }
        }
    }
}

@Composable
private fun NexoPetAnimatedFrame(
    mood: NexoPetMood,
    size: Dp,
    contentDescription: String?,
    shouldAnimate: Boolean,
) {
    val appContext = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val targetPx = remember(size, density) {
        with(density) { (size.toPx() * 1.35f).toInt().coerceIn(72, 256) }
    }

    var decodedDrawable by remember(mood.assetPath, targetPx) { mutableStateOf<Drawable?>(null) }
    var fallbackBitmap by remember(mood.assetPath) {
        mutableStateOf(NexoPetAssetCache.peekFallbackBitmap(mood.assetPath))
    }
    val latestShouldAnimate by rememberUpdatedState(shouldAnimate)

    LaunchedEffect(appContext, mood.assetPath, targetPx) {
        val drawable = NexoPetAssetCache.decodeAnimatedDrawable(
            appContext = appContext,
            assetPath = mood.assetPath,
            targetPx = targetPx,
        )
        if (drawable != null) {
            decodedDrawable = drawable
            return@LaunchedEffect
        }
        fallbackBitmap = NexoPetAssetCache.decodeFallbackBitmap(
            appContext = appContext,
            assetPath = mood.assetPath,
        )
    }

    DisposableEffect(decodedDrawable, shouldAnimate) {
        val anim = decodedDrawable as? Animatable
        if (anim != null) {
            if (shouldAnimate) {
                if (!anim.isRunning) anim.start()
            } else {
                if (anim.isRunning) anim.stop()
            }
        }
        onDispose {
            (decodedDrawable as? Animatable)?.stop()
        }
    }

    val activeDrawable = decodedDrawable
    if (activeDrawable != null) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                ImageView(viewContext).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = false
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    this.contentDescription = contentDescription
                    setImageDrawable(activeDrawable)
                    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(v: View) {
                            val currentAnim = (v as? ImageView)?.drawable as? Animatable ?: return
                            if (latestShouldAnimate && !currentAnim.isRunning) currentAnim.start()
                        }

                        override fun onViewDetachedFromWindow(v: View) {
                            ((v as? ImageView)?.drawable as? Animatable)?.stop()
                        }
                    })
                    post {
                        val anim = drawable as? Animatable ?: return@post
                        if (isAttachedToWindow && latestShouldAnimate && !anim.isRunning) anim.start()
                    }
                }
            },
            update = { imageView ->
                imageView.contentDescription = contentDescription
                if (imageView.drawable !== activeDrawable) {
                    imageView.setImageDrawable(activeDrawable)
                }
                val anim = activeDrawable as? Animatable
                if (anim != null) {
                    if (latestShouldAnimate && !anim.isRunning) {
                        if (imageView.isAttachedToWindow) {
                            anim.start()
                        } else {
                            imageView.post {
                                if (imageView.isAttachedToWindow && latestShouldAnimate && !anim.isRunning) anim.start()
                            }
                        }
                    } else if (!latestShouldAnimate && anim.isRunning) {
                        anim.stop()
                    }
                }
            },
            onRelease = { imageView ->
                (imageView.drawable as? Animatable)?.stop()
                imageView.setImageDrawable(null)
            },
        )
    } else {
        val bitmap = fallbackBitmap
        if (bitmap != null) {
            Image(
                bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Image(
                painter = painterResource(mood.fallbackDrawableRes),
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
