package io.github.mangi.nexo.data.repository

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local wallpaper media helper storing SAF-selected static images and animated GIF/WebP files
 * inside app-private `filesDir/wallpapers/`. Video formats (e.g. MP4) are explicitly rejected.
 */
object ChatWallpaperStorage {
    private const val DIR_NAME = "wallpapers"
    private const val MAX_WALLPAPER_BYTES = 24L * 1024L * 1024L

    data class ImportedWallpaper(
        val uri: String,
        val kind: String, // "IMAGE" or "ANIMATED"
        val file: File,
    )

    fun wallpaperDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    suspend fun importFromUri(
        context: Context,
        sourceUri: Uri,
        expectedKind: String? = null,
    ): Result<ImportedWallpaper> = withContext(Dispatchers.IO) {
        runCatching {
            val appContext = context.applicationContext
            val resolver = appContext.contentResolver
            val mimeType = resolver.getType(sourceUri)?.lowercase().orEmpty()
            require(!mimeType.startsWith("video/")) { "不支持视频格式壁纸，请选择静态图片或动态 GIF/WebP" }

            val ext = resolveExtension(mimeType, sourceUri)
            val isAnimatedMime = mimeType == "image/gif" || mimeType == "image/webp" || ext == "gif" || ext == "webp"
            val resolvedKind = when (expectedKind?.uppercase()) {
                "ANIMATED" -> if (isAnimatedMime) "ANIMATED" else "IMAGE"
                "IMAGE" -> "IMAGE"
                else -> if (isAnimatedMime) "ANIMATED" else "IMAGE"
            }

            val dir = wallpaperDir(appContext)
            val target = File(dir, "chat_wallpaper_${System.currentTimeMillis()}.$ext")
            try {
                resolver.openInputStream(sourceUri)?.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_WALLPAPER_BYTES) {
                                throw IOException("壁纸文件过大（上限 24MB）")
                            }
                            output.write(buffer, 0, read)
                        }
                        if (total == 0L) {
                            throw IOException("所选壁纸文件为空")
                        }
                    }
                } ?: throw IOException("无法读取所选壁纸文件")
            } catch (failure: Throwable) {
                target.delete()
                throw failure
            }

            // Remove stale wallpaper copies to avoid unbounded disk growth.
            dir.listFiles()?.forEach { existing ->
                if (existing.absolutePath != target.absolutePath && existing.name.startsWith("chat_wallpaper_")) {
                    existing.delete()
                }
            }

            ImportedWallpaper(
                uri = Uri.fromFile(target).toString(),
                kind = resolvedKind,
                file = target,
            )
        }
    }

    suspend fun clearStoredWallpapers(context: Context) = withContext(Dispatchers.IO) {
        runCatching {
            wallpaperDir(context).listFiles()?.forEach { file ->
                if (file.name.startsWith("chat_wallpaper_")) {
                    file.delete()
                }
            }
        }
    }

    fun resolveLocalFile(uriString: String): File? {
        if (uriString.isBlank()) return null
        val file = if (uriString.startsWith("file://")) {
            Uri.parse(uriString).path?.let(::File)
        } else {
            File(uriString)
        }
        return file?.takeIf { it.exists() && it.isFile && it.length() > 0L }
    }

    private fun resolveExtension(mimeType: String, uri: Uri): String {
        val fromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.lowercase()
        if (!fromMime.isNullOrBlank() && fromMime in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif")) {
            return if (fromMime == "jpeg") "jpg" else fromMime
        }
        val path = uri.lastPathSegment?.lowercase().orEmpty()
        val dot = path.substringAfterLast('.', "")
        if (dot in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif")) {
            return if (dot == "jpeg") "jpg" else dot
        }
        return "png"
    }
}
