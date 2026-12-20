package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.nexoRenderingActive
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.ChatWallpaperStorage
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class ChatWallpaperKind(val id: String) {
    NONE("NONE"),
    IMAGE("IMAGE"),
    ANIMATED("ANIMATED"),
    SHADER("SHADER"),
}

internal enum class ChatWallpaperShaderPreset(val id: String) {
    LIQUID_AURORA("LIQUID_AURORA"),
    PEARL_GLASS("PEARL_GLASS"),
    STARDUST_DRIFT("STARDUST_DRIFT"),
    SOFT_RIPPLE("SOFT_RIPPLE"),
}

private const val MAX_STATIC_WALLPAPER_PX = 2048
private const val MAX_ANIMATED_WALLPAPER_PX = 1440
private val SUPPORTED_STATIC_MIMES = setOf("image/png", "image/jpeg", "image/jpg", "image/webp", "image/heif", "image/heic", "image/avif")
private val SUPPORTED_ANIMATED_MIMES = setOf("image/gif", "image/webp")

internal fun normalizeWallpaperKind(raw: String?): ChatWallpaperKind = when (raw?.trim()?.uppercase()) {
    "IMAGE" -> ChatWallpaperKind.IMAGE
    "ANIMATED" -> ChatWallpaperKind.ANIMATED
    "SHADER" -> ChatWallpaperKind.SHADER
    else -> ChatWallpaperKind.NONE
}

internal fun normalizeWallpaperShaderPreset(raw: String?): ChatWallpaperShaderPreset = when (raw?.trim()?.uppercase()) {
    "PEARL_GLASS" -> ChatWallpaperShaderPreset.PEARL_GLASS
    "STARDUST_DRIFT" -> ChatWallpaperShaderPreset.STARDUST_DRIFT
    "SOFT_RIPPLE" -> ChatWallpaperShaderPreset.SOFT_RIPPLE
    else -> ChatWallpaperShaderPreset.LIQUID_AURORA
}

/** Explicitly allows static images and GIF/WebP only; rejects MP4 and all video MIME formats. */
internal fun isSupportedWallpaperMime(mimeType: String?): Boolean {
    val normalized = mimeType?.trim()?.lowercase().orEmpty()
    if (normalized.isEmpty() || normalized.startsWith("video/")) return false
    return normalized in SUPPORTED_STATIC_MIMES || normalized in SUPPORTED_ANIMATED_MIMES
}

internal fun isAnimatedWallpaperMime(mimeType: String?, fileName: String? = null): Boolean {
    val normalized = mimeType?.trim()?.lowercase().orEmpty()
    if (normalized.startsWith("video/")) return false
    if (normalized in SUPPORTED_ANIMATED_MIMES) return true
    if (normalized.isNotEmpty()) return false
    val ext = fileName?.trim()?.lowercase()?.substringAfterLast('.', "").orEmpty()
    return ext == "gif" || ext == "webp"
}

internal fun computeBoundedSampleSize(srcWidth: Int, srcHeight: Int, maxEdgePx: Int = MAX_STATIC_WALLPAPER_PX): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || maxEdgePx <= 0) return 1
    var sample = 1
    val longest = max(srcWidth, srcHeight)
    while ((longest / sample) > maxEdgePx) sample *= 2
    return sample
}

/**
 * True when [io.github.mangi.nexo.ui.app.AgentAppShell] is already rendering the full-bleed
 * edge-to-edge wallpaper behind the Home Scaffold, so nested [ChatWallpaperLayer] instances
 * inside chat/meeting bodies only mount the clock overlay without redrawing the wallpaper.
 */
internal val LocalHomeWallpaperHostedInShell = staticCompositionLocalOf { false }

internal fun hasActiveChatWallpaper(appearance: AppearanceSettings): Boolean =
    when (normalizeWallpaperKind(appearance.wallpaperKind)) {
        ChatWallpaperKind.NONE -> false
        ChatWallpaperKind.SHADER -> true
        ChatWallpaperKind.IMAGE, ChatWallpaperKind.ANIMATED -> appearance.wallpaperUri.isNotBlank()
    }

/**
 * 4-in-1 Chat & Meeting Wallpaper Layer (NONE / Static IMAGE / Lifecycle-paused ANIMATED GIF·WebP /
 * 4 Native AGSL Live SHADER presets) with optional minimalist clock overlay mounted on top.
 */
@Composable
internal fun ChatWallpaperLayer(
    isConversationEmpty: Boolean,
    modifier: Modifier = Modifier,
    renderClock: Boolean = true,
    appearanceOverride: AppearanceSettings? = null,
    active: Boolean = true,
) {
    val appearance = appearanceOverride ?: LocalAppearanceSettings.current
    val kind = normalizeWallpaperKind(appearance.wallpaperKind)
    val hasActiveWallpaper = hasActiveChatWallpaper(appearance)
    val hostedInShell = appearanceOverride == null && LocalHomeWallpaperHostedInShell.current
    val showClock = renderClock && appearance.wallpaperClockEnabled

    if (hostedInShell) {
        if (showClock) {
            ChatWallpaperClockWidget(
                isConversationEmpty = isConversationEmpty,
                modifier = modifier,
                hasActiveWallpaper = hasActiveWallpaper,
                appearanceOverride = appearanceOverride,
            )
        }
        return
    }
    if (!hasActiveWallpaper && !showClock) return
    if (!hasActiveWallpaper) {
        // Wallpaper is NONE (or unset URI) with clock enabled: mount only the isolated clock leaf.
        ChatWallpaperClockWidget(
            isConversationEmpty = isConversationEmpty,
            modifier = modifier,
            hasActiveWallpaper = false,
            appearanceOverride = appearanceOverride,
        )
        return
    }

    val blurDp = if (appearance.wallpaperBlurDp.isFinite()) appearance.wallpaperBlurDp.coerceIn(0f, 24f) else 0f
    val scrimAlpha = if (appearance.wallpaperScrimAlpha.isFinite()) appearance.wallpaperScrimAlpha.coerceIn(0f, 0.75f) else 0.22f
    val shaderPreset = normalizeWallpaperShaderPreset(appearance.wallpaperShaderPreset)
    val darkTheme = MiuixTheme.colorScheme.surface.luminance() < 0.42f

    Box(modifier = modifier.fillMaxSize()) {
        when (kind) {
            ChatWallpaperKind.NONE -> Unit
            ChatWallpaperKind.IMAGE -> StaticImageWallpaper(appearance.wallpaperUri, blurDp)
            ChatWallpaperKind.ANIMATED -> AnimatedDrawableWallpaper(appearance.wallpaperUri, blurDp, active)
            ChatWallpaperKind.SHADER -> LiveShaderWallpaper(shaderPreset, blurDp, darkTheme, appearance.animationSpeedScale, active)
        }
        if (scrimAlpha > 0.005f) {
            val scrimBase = if (darkTheme) Color.Black else MiuixTheme.colorScheme.surface
            Spacer(Modifier.fillMaxSize().background(scrimBase.copy(alpha = scrimAlpha)))
        }
        if (showClock) {
            ChatWallpaperClockWidget(
                isConversationEmpty = isConversationEmpty,
                hasActiveWallpaper = true,
                appearanceOverride = appearanceOverride,
            )
        }
    }
}

private data class CachedStaticWallpaper(
    val bitmap: ImageBitmap,
    val lastModified: Long,
    val fileLength: Long,
)

internal fun clearStaticWallpaperBitmapCache() {
    StaticWallpaperBitmapCache.evictAll()
}

private object StaticWallpaperBitmapCache {
    private val cache = LruCache<String, CachedStaticWallpaper>(2)

    fun peek(uriString: String): ImageBitmap? = cache.get(uriString)?.bitmap

    fun evictAll() {
        cache.evictAll()
    }

    suspend fun load(context: Context, uriString: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val localFile = ChatWallpaperStorage.resolveLocalFile(uriString)
        val hasLocalFile = localFile != null && localFile.isFile
        val stamp = if (hasLocalFile) localFile.lastModified() else -1L
        val length = if (hasLocalFile) localFile.length() else -1L
        if (hasLocalFile) {
            cache.get(uriString)?.takeIf { it.lastModified == stamp && it.fileLength == length }?.let { return@withContext it.bitmap }
        } else {
            cache.get(uriString)?.let { return@withContext it.bitmap }
        }
        decodeStaticWallpaperBitmap(context, uriString)?.asImageBitmap()?.also { decoded ->
            cache.put(uriString, CachedStaticWallpaper(decoded, stamp, length))
        }
    }
}

@Composable
private fun StaticImageWallpaper(uriString: String, blurDp: Float) {
    if (uriString.isBlank()) return
    findGalleryWallpaperPreset(uriString)?.let { preset ->
        GalleryPresetWallpaperCanvas(preset = preset, blurDp = blurDp)
        return
    }
    val context = LocalContext.current
    val initialBitmap = remember(uriString) { StaticWallpaperBitmapCache.peek(uriString) }
    val bitmap by produceState(
        initialValue = initialBitmap,
        context,
        uriString,
    ) {
        value = StaticWallpaperBitmapCache.load(context, uriString)
    }
    val resolved = bitmap ?: return
    Image(
        bitmap = resolved,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize().then(if (blurDp > 0.25f) Modifier.blur(blurDp.dp) else Modifier),
    )
}

@Composable
private fun AnimatedDrawableWallpaper(uriString: String, blurDp: Float, active: Boolean) {
    if (uriString.isBlank()) return
    val context = LocalContext.current
    val motionActive = nexoRenderingActive() && active
    val blurPx = with(LocalDensity.current) { blurDp.dp.toPx() }
    val drawable by produceState<Drawable?>(null, context, uriString) {
        value = withContext(Dispatchers.IO) { decodeAnimatedWallpaperDrawable(context, uriString) }
    }
    val currentDrawable = drawable ?: return

    DisposableEffect(currentDrawable, motionActive) {
        val animated = currentDrawable as? AnimatedImageDrawable
        if (motionActive) animated?.start() else animated?.stop()
        onDispose { animated?.stop() }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { viewContext ->
            ImageView(viewContext).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageDrawable(currentDrawable)
                applyViewBlurEffect(this, blurPx)
            }
        },
        update = { imageView ->
            if (imageView.drawable !== currentDrawable) imageView.setImageDrawable(currentDrawable)
            (currentDrawable as? AnimatedImageDrawable)?.let {
                if (motionActive && !it.isRunning) it.start()
                if (!motionActive && it.isRunning) it.stop()
            }
            applyViewBlurEffect(imageView, blurPx)
        },
        onRelease = { imageView ->
            (imageView.drawable as? AnimatedImageDrawable)?.stop()
            imageView.setImageDrawable(null)
        },
    )
}

private fun applyViewBlurEffect(view: ImageView, blurPx: Float) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val normalized = if (blurPx > 0.5f) (blurPx * 4f).roundToInt() / 4f else 0f
        if (view.tag == normalized) return
        view.tag = normalized
        view.setRenderEffect(if (normalized > 0.5f) RenderEffect.createBlurEffect(normalized, normalized, Shader.TileMode.CLAMP) else null)
    }
}

@Composable
private fun LiveShaderWallpaper(
    preset: ChatWallpaperShaderPreset,
    blurDp: Float,
    darkTheme: Boolean,
    speedScale: Float,
    active: Boolean,
) {
    val motionActive = nexoRenderingActive() && active
    val accent = MiuixTheme.colorScheme.primary
    val base = MiuixTheme.colorScheme.surface
    val clampedSpeed = if (speedScale.isFinite()) speedScale.coerceIn(0.4f, 1.6f) else 1f
    // Keep elapsedSeconds in a FloatState read ONLY inside drawBehind so 120Hz shader animation
    // triggers zero recompositions of this composable or any chat timeline siblings.
    val elapsedSecondsState = remember(preset) { mutableFloatStateOf(0f) }

    LaunchedEffect(motionActive, preset, clampedSpeed) {
        if (motionActive) {
            var lastFrameNanos = 0L
            while (true) {
                withFrameNanos { frameNanos ->
                    if (lastFrameNanos != 0L) {
                        val dt = ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                        elapsedSecondsState.floatValue = (elapsedSecondsState.floatValue + dt * clampedSpeed) % 3600f
                    }
                    lastFrameNanos = frameNanos
                }
            }
        }
    }

    val runtimeShader = remember(preset) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(agslSourceForPreset(preset)) }.getOrNull()
        } else null
    }
    val shaderBrush = remember(runtimeShader) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runtimeShader != null) {
            ShaderBrush(runtimeShader)
        } else null
    }
    val drawMod = remember(preset, darkTheme, accent, base, runtimeShader, shaderBrush, elapsedSecondsState) {
        Modifier.drawWithCache {
            val radiusA = (size.maxDimension * 0.78f).coerceAtLeast(1f)
            val radiusB = (size.maxDimension * 0.68f).coerceAtLeast(1f)
            val tintA = when (preset) {
                ChatWallpaperShaderPreset.LIQUID_AURORA -> accent.copy(alpha = if (darkTheme) 0.42f else 0.26f)
                ChatWallpaperShaderPreset.PEARL_GLASS -> Color(0xFFA8D8FF).copy(alpha = if (darkTheme) 0.34f else 0.30f)
                ChatWallpaperShaderPreset.STARDUST_DRIFT -> Color(0xFF7B8CFF).copy(alpha = if (darkTheme) 0.32f else 0.20f)
                ChatWallpaperShaderPreset.SOFT_RIPPLE -> accent.copy(alpha = if (darkTheme) 0.30f else 0.22f)
            }
            val tintB = when (preset) {
                ChatWallpaperShaderPreset.LIQUID_AURORA -> Color(0xFF45D9C8).copy(alpha = if (darkTheme) 0.30f else 0.18f)
                ChatWallpaperShaderPreset.PEARL_GLASS -> Color(0xFFF6C2E8).copy(alpha = if (darkTheme) 0.28f else 0.26f)
                ChatWallpaperShaderPreset.STARDUST_DRIFT -> accent.copy(alpha = if (darkTheme) 0.22f else 0.14f)
                ChatWallpaperShaderPreset.SOFT_RIPPLE -> Color(0xFF69C5F5).copy(alpha = if (darkTheme) 0.24f else 0.18f)
            }
            val brushA = Brush.radialGradient(listOf(tintA, Color.Transparent), Offset.Zero, radiusA)
            val brushB = Brush.radialGradient(listOf(tintB, Color.Transparent), Offset.Zero, radiusB)
            val rippleStroke = Stroke(2.dp.toPx())
            onDrawBehind {
                if (size.width <= 1f || size.height <= 1f) return@onDrawBehind
                val time = elapsedSecondsState.floatValue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runtimeShader != null && shaderBrush != null) {
                    runtimeShader.setFloatUniform("iResolution", size.width, size.height)
                    runtimeShader.setFloatUniform("iTime", time)
                    runtimeShader.setFloatUniform("iDark", if (darkTheme) 1f else 0f)
                    runtimeShader.setFloatUniform("iAccent", accent.red, accent.green, accent.blue)
                    runtimeShader.setFloatUniform("iBase", base.red, base.green, base.blue)
                    drawRect(brush = shaderBrush)
                } else {
                    drawFallbackShaderCanvas(preset, time, accent, base, brushA, radiusA, brushB, radiusB, rippleStroke)
                }
            }
        }
    }
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .then(if (blurDp > 0.25f) Modifier.blur(blurDp.dp) else Modifier)
            .then(drawMod),
    )
}

private fun DrawScope.drawFallbackShaderCanvas(
    preset: ChatWallpaperShaderPreset,
    time: Float,
    accent: Color,
    base: Color,
    brushA: Brush,
    radiusA: Float,
    brushB: Brush,
    radiusB: Float,
    rippleStroke: Stroke,
) {
    val phase = time * 0.45f
    val driftX = (0.5f + 0.28f * cos(phase.toDouble()).toFloat()) * size.width
    val driftY = (0.45f + 0.25f * sin((phase * 0.8f).toDouble()).toFloat()) * size.height
    drawRect(color = base)
    withTransform({ translate(left = driftX, top = driftY) }) {
        drawCircle(brush = brushA, radius = radiusA, center = Offset.Zero)
    }
    withTransform({ translate(left = size.width - driftX * 0.8f, top = size.height - driftY * 0.75f) }) {
        drawCircle(brush = brushB, radius = radiusB, center = Offset.Zero)
    }
    if (preset == ChatWallpaperShaderPreset.STARDUST_DRIFT) {
        for (i in 0 until 10) {
            val angle = i * 2.1 + phase * 0.4
            val cx = ((0.12f + (i * 0.083f)) % 0.88f + 0.06f * sin(angle).toFloat()) * size.width
            val cy = ((0.10f + (i * 0.117f)) % 0.85f + 0.05f * cos(angle).toFloat()) * size.height
            val glow = (0.12f + 0.10f * sin((phase * 1.3f + i).toDouble()).toFloat()).coerceIn(0.04f, 0.28f)
            drawCircle(Color.White.copy(alpha = glow), 18f + (i % 4) * 14f, Offset(cx, cy))
        }
    } else if (preset == ChatWallpaperShaderPreset.SOFT_RIPPLE) {
        for (ring in 1..3) {
            val radius = ((phase * 0.18f + ring * 0.33f) % 1f) * size.maxDimension * 0.65f
            val alpha = (1f - radius / (size.maxDimension * 0.65f)).coerceIn(0f, 1f) * 0.20f
            drawCircle(accent.copy(alpha = alpha), radius, Offset(size.width * 0.5f, size.height * 0.44f), style = rippleStroke)
        }
    }
}

private fun decodeStaticWallpaperBitmap(context: Context, uriString: String): Bitmap? = runCatching {
    val source = buildImageDecoderSource(context, uriString) ?: return null
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val srcW = info.size.width.coerceAtLeast(1)
        val srcH = info.size.height.coerceAtLeast(1)
        val sample = computeBoundedSampleSize(srcW, srcH, MAX_STATIC_WALLPAPER_PX)
        if (sample > 1) {
            decoder.setTargetSize((srcW / sample).coerceAtLeast(1), (srcH / sample).coerceAtLeast(1))
        } else if (max(srcW, srcH) > MAX_STATIC_WALLPAPER_PX) {
            val scale = MAX_STATIC_WALLPAPER_PX.toFloat() / max(srcW, srcH).toFloat()
            decoder.setTargetSize((srcW * scale).roundToInt().coerceAtLeast(1), (srcH * scale).roundToInt().coerceAtLeast(1))
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}.getOrNull()

private fun decodeAnimatedWallpaperDrawable(context: Context, uriString: String): Drawable? = runCatching {
    val source = buildImageDecoderSource(context, uriString) ?: return null
    ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
        val srcW = info.size.width.coerceAtLeast(1)
        val srcH = info.size.height.coerceAtLeast(1)
        val longest = max(srcW, srcH)
        if (longest > MAX_ANIMATED_WALLPAPER_PX) {
            val scale = MAX_ANIMATED_WALLPAPER_PX.toFloat() / longest.toFloat()
            decoder.setTargetSize((srcW * scale).roundToInt().coerceAtLeast(1), (srcH * scale).roundToInt().coerceAtLeast(1))
        }
    }
}.getOrNull()

private fun buildImageDecoderSource(context: Context, uriString: String): ImageDecoder.Source? {
    ChatWallpaperStorage.resolveLocalFile(uriString)?.let { return ImageDecoder.createSource(it) }
    if (uriString.startsWith("content://")) {
        val uri = Uri.parse(uriString)
        val mime = context.contentResolver.getType(uri)
        if (mime != null && !isSupportedWallpaperMime(mime)) return null
        return ImageDecoder.createSource(context.contentResolver, uri)
    }
    return null
}

internal fun agslSourceForPreset(preset: ChatWallpaperShaderPreset): String = when (preset) {
    ChatWallpaperShaderPreset.LIQUID_AURORA -> AGSL_LIQUID_AURORA
    ChatWallpaperShaderPreset.PEARL_GLASS -> AGSL_PEARL_GLASS
    ChatWallpaperShaderPreset.STARDUST_DRIFT -> AGSL_STARDUST_DRIFT
    ChatWallpaperShaderPreset.SOFT_RIPPLE -> AGSL_SOFT_RIPPLE
}

private const val AGSL_LIQUID_AURORA = """
uniform float2 iResolution;
uniform float iTime;
uniform float iDark;
uniform float3 iAccent;
uniform float3 iBase;
half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(iResolution, float2(1.0));
    float t = iTime * 0.24;
    float w1 = sin(uv.x * 3.1 + t * 1.15 + sin(uv.y * 2.4 - t * 0.7) * 0.85);
    float w2 = cos(uv.x * 2.2 - t * 0.85 + cos(uv.y * 3.3 + t * 0.6) * 0.9);
    float r1 = exp(-abs(uv.y - (0.34 + 0.14 * w1)) * 5.2);
    float r2 = exp(-abs(uv.y - (0.62 + 0.15 * w2)) * 4.6);
    float r3 = exp(-abs(uv.x - (0.50 + 0.24 * sin(t * 0.5 + uv.y * 2.1))) * 3.2) * 0.55;
    float3 cMint = mix(float3(0.24, 0.88, 0.78), iAccent, 0.38);
    float3 cViolet = mix(float3(0.56, 0.44, 0.96), iAccent, 0.45);
    float3 col = mix(mix(iBase, float3(0.95, 0.97, 1.00), 0.35), mix(iBase, float3(0.05, 0.07, 0.12), 0.52), iDark);
    float gain = mix(0.32, 0.62, iDark);
    col = mix(col, iAccent, clamp(r1 * gain, 0.0, 0.78));
    col = mix(col, cMint, clamp(r2 * gain * 0.82, 0.0, 0.68));
    col = mix(col, cViolet, clamp(r3 * gain * 0.75, 0.0, 0.55));
    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""

private const val AGSL_PEARL_GLASS = """
uniform float2 iResolution;
uniform float iTime;
uniform float iDark;
uniform float3 iAccent;
uniform float3 iBase;
half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(iResolution, float2(1.0));
    float t = iTime * 0.20;
    float diag = uv.x * 1.35 + uv.y * 0.95;
    float wave = sin(diag * 4.2 - t * 1.1 + cos(uv.y * 3.8 + t * 0.7) * 0.75);
    float caustic = 0.5 + 0.5 * sin(uv.x * 5.2 - uv.y * 4.1 + t * 0.9 + wave * 1.1);
    float sheen = pow(clamp(caustic, 0.0, 1.0), 2.4);
    float band = 0.5 + 0.5 * sin(diag * 3.0 + t * 0.65);
    float3 pearl = mix(mix(float3(0.68, 0.87, 1.00), float3(0.96, 0.78, 0.94), band), float3(0.75, 0.96, 0.90), 0.5 + 0.5 * wave);
    pearl = mix(pearl, iAccent, 0.24);
    float3 col = mix(mix(iBase, float3(0.97, 0.98, 1.00), 0.45), mix(iBase, float3(0.07, 0.08, 0.13), 0.45), iDark);
    col = mix(col, pearl, clamp(0.18 + sheen * mix(0.36, 0.42, iDark), 0.0, 0.68));
    col += pearl * (sheen * mix(0.10, 0.18, iDark));
    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""

private const val AGSL_STARDUST_DRIFT = """
uniform float2 iResolution;
uniform float iTime;
uniform float iDark;
uniform float3 iAccent;
uniform float3 iBase;
float hash21(float2 p) {
    p = fract(p * float2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}
half4 main(float2 fragCoord) {
    float2 res = max(iResolution, float2(1.0));
    float2 uv = fragCoord / res;
    float2 p = float2((uv.x - 0.5) * (res.x / res.y), uv.y - 0.5);
    float t = iTime * 0.14;
    float3 col = mix(mix(iBase, float3(0.94, 0.96, 0.99), 0.40), mix(iBase, float3(0.04, 0.06, 0.11), 0.58), iDark);
    float nebula = exp(-length(p - float2(0.18 * sin(t), 0.15 * cos(t * 0.8))) * 1.9);
    col = mix(col, iAccent, nebula * mix(0.18, 0.34, iDark));
    float3 glowCol = mix(iAccent, float3(0.92, 0.96, 1.00), mix(0.35, 0.72, iDark));
    float stars = 0.0;
    for (int layer = 0; layer < 2; layer++) {
        float scale = layer == 0 ? 4.5 : 8.5;
        float2 gv = p * scale + float2(t * (0.18 + float(layer) * 0.12), -t * 0.22);
        float2 f = fract(gv) - 0.5;
        float h = hash21(floor(gv) + float(layer) * 19.7);
        float d = length(f - float2(h - 0.5, fract(h * 17.3) - 0.5) * 0.55);
        float pulse = 0.62 + 0.38 * sin(iTime * (0.9 + h * 1.4) + h * 6.283);
        stars += smoothstep(layer == 0 ? 0.24 : 0.11, 0.0, d) * pulse * (layer == 0 ? 0.32 : 0.45);
    }
    col = mix(col, glowCol, clamp(stars * mix(0.45, 0.85, iDark), 0.0, 0.78));
    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""

private const val AGSL_SOFT_RIPPLE = """
uniform float2 iResolution;
uniform float iTime;
uniform float iDark;
uniform float3 iAccent;
uniform float3 iBase;
half4 main(float2 fragCoord) {
    float2 res = max(iResolution, float2(1.0));
    float2 uv = fragCoord / res;
    float2 p = float2((uv.x - 0.5) * (res.x / res.y), uv.y - 0.5);
    float t = iTime * 0.55;
    float d1 = length(p - float2(0.18 * sin(t * 0.25), 0.14 * cos(t * 0.22)));
    float d2 = length(p - float2(-0.22 * cos(t * 0.20), -0.16 * sin(t * 0.28)));
    float d3 = length(p - float2(0.06 * sin(t * 0.31), -0.24 + 0.10 * cos(t * 0.18)));
    float r = sin(d1 * 14.0 - t * 1.35) * exp(-d1 * 2.2)
            + sin(d2 * 11.5 - t * 1.05 + 1.4) * exp(-d2 * 2.0) * 0.85
            + sin(d3 * 9.5 - t * 0.85 + 2.6) * exp(-d3 * 1.8) * 0.65;
    float3 col = mix(mix(iBase, float3(0.94, 0.97, 0.99), 0.38), mix(iBase, float3(0.05, 0.08, 0.12), 0.50), iDark);
    float3 aqua = mix(iAccent, float3(0.42, 0.82, 0.98), 0.40);
    col = mix(col, aqua, clamp(smoothstep(-0.35, 1.15, r) * mix(0.24, 0.44, iDark), 0.0, 0.56));
    col += aqua * (pow(clamp(r * 0.5 + 0.5, 0.0, 1.0), 4.0) * mix(0.08, 0.16, iDark));
    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""
