package io.github.mangi.nexo.ui.components

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/** 角色在对话与列表中的身份信息；头像路径为空时用名字生成字标头像。 */
@Immutable
internal data class RoleplayChatUi(
    val characterName: String,
    val avatarPath: String?,
    val userName: String,
)

/** 当前对话绑定的角色；普通 Agent 对话为 null，消息与空态据此切换为角色样式。 */
internal val LocalRoleplayChat = staticCompositionLocalOf<RoleplayChatUi?> { null }

/**
 * 角色图片解码缓存。角色卡原图常为 1024px 以上的 PNG，按显示尺寸降采样后缓存，
 * 列表滚动与消息重组都只命中内存；键包含目标尺寸，避免小头像复用大图浪费内存。
 */
private data class CachedCharacterImage(
    val bitmap: ImageBitmap,
    val lastModified: Long,
)

internal object CharacterImageCache {
    private val cache = object : LruCache<String, CachedCharacterImage>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedCharacterImage): Int =
            value.bitmap.width * value.bitmap.height * 4
    }

    private val cacheLock = Any()
    private var cacheGeneration = 0L

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) = synchronized(cacheLock) {
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                cacheGeneration++
                cache.evictAll()
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                cacheGeneration++
                cache.trimToSize(12 * 1024 * 1024)
            }
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                cacheGeneration++
                cache.trimToSize(24 * 1024 * 1024)
            }
        }
    }

    fun clear() = synchronized(cacheLock) {
        cacheGeneration++
        cache.evictAll()
    }

    // 纯内存 O(1) 命中，严禁在主线程组合阶段触发 File.lastModified() 磁盘 stat()。
    fun peek(path: String, maxPx: Int): ImageBitmap? = cache.get(memoryKey(path, maxPx))?.bitmap

    suspend fun load(
        path: String,
        maxPx: Int,
        beforeCache: suspend () -> Unit = {},
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        val generation = synchronized(cacheLock) { cacheGeneration }
        val key = memoryKey(path, maxPx)
        val file = File(path)
        if (!file.isFile) {
            cache.remove(key)
            return@withContext null
        }
        val modified = file.lastModified()
        cache.get(key)?.let { cached ->
            if (cached.lastModified == modified) return@withContext cached.bitmap
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
        val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return@withContext null
        val image = bitmap.asImageBitmap()
        beforeCache()
        synchronized(cacheLock) {
            if (generation == cacheGeneration) cache.put(key, CachedCharacterImage(image, modified))
        }
        image
    }

    private fun memoryKey(path: String, maxPx: Int) = "$path#$maxPx"
}

/** 按显示尺寸异步解码角色图片；缓存命中时首帧即有图，不闪字标占位。 */
@Composable
internal fun rememberCharacterImage(path: String?, displaySize: Dp): ImageBitmap? {
    val maxPx = with(LocalDensity.current) { displaySize.roundToPx() }.coerceIn(32, 1024)
    val image by produceState(initialValue = path?.let { CharacterImageCache.peek(it, maxPx) }, path, maxPx) {
        value = path?.let { CharacterImageCache.load(it, maxPx) }
    }
    return image
}

/**
 * 角色头像：有图时按裁剪填满，人物脸部通常在画面上方，因此纵向对齐顶部；
 * 无图时用名字首字与稳定配色生成字标，同一角色在所有页面颜色一致。
 */
@Composable
internal fun CharacterAvatar(
    name: String,
    avatarPath: String?,
    size: Dp,
    shape: Shape,
    modifier: Modifier = Modifier.size(size),
    image: ImageBitmap? = rememberCharacterImage(avatarPath, size),
) {
    // size 决定解码分辨率；布局尺寸由 modifier 决定，默认即正方形 size，调用方可改为竖版或铺满。
    Box(
        modifier = modifier.clip(shape),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.matchParentSize(),
            )
        } else {
            CharacterMonogram(name = name, size = size, modifier = Modifier.matchParentSize())
        }
    }
}

@Composable
internal fun CharacterMonogram(name: String, size: Dp, modifier: Modifier = Modifier.size(size)) {
    val gradient = monogramGradient(name)
    Box(
        modifier = modifier.background(Brush.linearGradient(gradient)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.trim().firstOrNull()?.uppercase() ?: "?",
            color = Color.White,
            fontWeight = FontWeight.Medium,
            fontSize = (size.value * 0.42f).sp,
        )
    }
}

/** 字标配色：低饱和的双色渐变，深浅色主题下白字都清晰；按名字散列取色，结果稳定。 */
private val MonogramPalette = listOf(
    listOf(Color(0xFFF58FA8), Color(0xFFC56CD6)),
    listOf(Color(0xFF7FA7F5), Color(0xFF6A6FE0)),
    listOf(Color(0xFF6CC9B4), Color(0xFF3E9FB8)),
    listOf(Color(0xFFF5B36C), Color(0xFFE07A5F)),
    listOf(Color(0xFFA48BEB), Color(0xFF6C63C9)),
    listOf(Color(0xFF8CC97A), Color(0xFF4FA37C)),
)

internal fun monogramGradient(name: String): List<Color> =
    MonogramPalette[Math.floorMod(name.trim().hashCode(), MonogramPalette.size)]
