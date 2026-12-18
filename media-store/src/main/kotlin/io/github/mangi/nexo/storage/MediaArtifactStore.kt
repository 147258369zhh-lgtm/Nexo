package io.github.mangi.nexo.storage

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

object MediaArtifactStore {
    const val MEDIA_DIR_NAME: String = "media_artifacts"
    const val SCHEME: String = "nexo-media://"

    private val DATA_IMAGE_REGEX = Regex(
        """^data:image/([a-zA-Z0-9.+_-]+)(?:;[a-zA-Z0-9._=-]+)*;base64,(.+)$""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val SAFE_ARTIFACT_NAME_REGEX = Regex("""^[a-f0-9]{64}\.[a-z0-9]{1,8}$""")

    fun mediaDir(context: Context): File = File(context.applicationContext.filesDir, MEDIA_DIR_NAME)

    fun isMediaRef(ref: String?): Boolean = !ref.isNullOrBlank() && ref.startsWith(SCHEME)

    fun isInlineDataImage(ref: String?): Boolean =
        !ref.isNullOrBlank() && ref.startsWith("data:image/", ignoreCase = true) && ";base64," in ref

    fun externalizeImageRef(context: Context, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(SCHEME)) return trimmed
        val match = DATA_IMAGE_REGEX.matchEntire(trimmed) ?: return trimmed
        val ext = normalizeExtension(match.groupValues[1])
        val decoded = runCatching { Base64.getMimeDecoder().decode(match.groupValues[2].trim()) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return trimmed
        return storeBytes(context, decoded, ext) ?: trimmed
    }

    fun externalizeImageRefs(context: Context, refs: List<String>): List<String> =
        refs.map { externalizeImageRef(context, it) }

    fun storeBytes(context: Context, bytes: ByteArray, extension: String = "png"): String? {
        if (bytes.isEmpty()) return null
        val ext = normalizeExtension(extension)
        val digest = sha256Hex(bytes)
        val fileName = "$digest.$ext"
        val dir = mediaDir(context)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return null
        val target = File(dir, fileName)
        if (target.isFile && target.length() == bytes.size.toLong()) {
            return "$SCHEME$fileName"
        }
        val tmp = File(dir, ".$fileName.${System.nanoTime()}.tmp")
        return try {
            tmp.writeBytes(bytes)
            moveAtomically(tmp, target)
            "$SCHEME$fileName"
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    fun resolveToFile(context: Context, ref: String): File? {
        val trimmed = ref.trim()
        if (!trimmed.startsWith(SCHEME)) return null
        val fileName = trimmed.removePrefix(SCHEME)
        if (!SAFE_ARTIFACT_NAME_REGEX.matches(fileName)) return null
        val dir = mediaDir(context)
        val candidate = File(dir, fileName)
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (canonicalCandidate.parentFile != canonicalDir) return null
        return canonicalCandidate.takeIf { it.isFile }
    }

    fun resolveToFileUri(context: Context, ref: String): String {
        val trimmed = ref.trim()
        if (!trimmed.startsWith(SCHEME)) return trimmed
        val file = resolveToFile(context, trimmed) ?: return trimmed
        return Uri.fromFile(file).toString()
    }

    fun readBytes(context: Context, ref: String): ByteArray? =
        resolveToFile(context, ref)?.let { file -> runCatching { file.readBytes() }.getOrNull() }

    fun stats(context: Context): Pair<Int, Long> {
        val dir = mediaDir(context)
        if (!dir.isDirectory) return 0 to 0L
        var count = 0
        var totalBytes = 0L
        dir.listFiles().orEmpty().forEach { entry ->
            if (entry.isFile && !entry.name.endsWith(".tmp") && !entry.name.startsWith(".")) {
                count += 1
                totalBytes += entry.length().coerceAtLeast(0L)
            }
        }
        return count to totalBytes
    }

    internal fun deleteAllForTests(context: Context) {
        mediaDir(context).deleteRecursively()
    }

    private fun normalizeExtension(rawSubtype: String): String {
        val lowered = rawSubtype.lowercase(Locale.US).substringBefore('+').trim()
        return when (lowered) {
            "jpeg", "pjpeg", "jpg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            "gif" -> "gif"
            "bmp" -> "bmp"
            "heic" -> "heic"
            "heif" -> "heif"
            "avif" -> "avif"
            "svg" -> "svg"
            else -> lowered.filter { it in 'a'..'z' || it in '0'..'9' }.take(8).ifEmpty { "bin" }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )
}
