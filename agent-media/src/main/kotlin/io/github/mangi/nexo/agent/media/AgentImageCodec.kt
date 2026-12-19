package io.github.mangi.nexo.agent.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.io.ByteArrayOutputStream
import java.io.File

object AgentImageCodec {
    fun fromBytes(
        bytes: ByteArray,
        source: String,
        mimeHint: String = "image/jpeg",
        maxBytes: Int = configuredAgentImageByteLimit(),
    ): AgentToolProtocol.ModelImage {
        require(bytes.isNotEmpty()) { "图片内容为空" }
        require(bytes.size <= maxBytes) { "图片数据过大：${bytes.size}" }
        // 已编码图片只读取尺寸和格式，正文保留原始字节。
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val recognizedImage = bytes.hasSupportedImageMagic()
        val mime = opts.outMimeType
            ?.takeIf { recognizedImage && it.isNotBlank() }
            ?: mimeHint.normalizedAgentImageMimeType()
        return AgentToolProtocol.ModelImage(
            reference = "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}",
            mimeType = mime,
            bytes = bytes.size,
            width = opts.outWidth.takeIf { recognizedImage && it > 0 },
            height = opts.outHeight.takeIf { recognizedImage && it > 0 },
            source = source
        )
    }

    /** 用户附件统一编码为模型兼容的 JPEG，并在发送前限制尺寸与字节预算。 */
    fun fromAttachmentBytes(
        bytes: ByteArray,
        source: String,
        mimeHint: String = "image/jpeg",
        targetBytes: Int = 480 * 1024,
    ): AgentToolProtocol.ModelImage =
        AgentModelImageEncoder.attachment(bytes, source, mimeHint, targetBytes)
            ?: error("无法解码图片")

    /** 已有截图编码直接透传，不解码像素、缩放或转换格式。 */
    fun fromScreenBytes(
        bytes: ByteArray,
        source: String,
        mimeHint: String = "image/png",
    ): AgentToolProtocol.ModelImage =
        fromBytes(bytes, source, mimeHint).copy(preserveOriginal = true)

    fun fromScreenBitmap(
        bitmap: Bitmap,
        source: String,
    ): AgentToolProtocol.ModelImage = AgentModelImageEncoder.screen(bitmap, source)

    /** 助理与 GUI 截图共用原始像素合同。 */
    fun fromScreenContextBitmap(
        bitmap: Bitmap,
        source: String,
    ): AgentToolProtocol.ModelImage = fromScreenBitmap(bitmap, source)

    /**
     * 为聊天列表生成独立的小预览。模型仍从 [image.reference] 读取原图，预览不会参与模型输入。
     */
    fun previewFromReference(
        context: Context,
        image: AgentToolProtocol.ModelImage,
    ): AgentToolProtocol.ModelImage? = AgentModelImageEncoder.preview(context, image)

    /** 文件工具图片会在发送模型前压缩，避免多张原图撑大 OpenAI 兼容请求体。 */
    fun fromToolFile(file: File, source: String): AgentToolProtocol.ModelImage? = runCatching {
        AgentModelImageEncoder.toolVision(file.readBytesLimited(), source)
    }.getOrNull()

    /** [onInlineBytes] accounts decoded input before attachment resizing or re-encoding. */
    fun fromReference(
        context: Context?,
        value: String,
        source: String,
        preserveOriginal: Boolean = false,
        maxBytes: Int = configuredAgentImageByteLimit(),
        onInlineBytes: (Int) -> Unit = {},
    ): AgentToolProtocol.ModelImage? {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return null
        if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return AgentToolProtocol.ModelImage(
                reference = trimmed,
                mimeType = "image/*",
                bytes = 0,
                source = source,
                preserveOriginal = preserveOriginal,
            )
        }
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            val markerIndex = trimmed.indexOf("base64,", ignoreCase = true)
            if (markerIndex < 0) return null
            val encoded = trimmed.substring(markerIndex + "base64,".length)
            if (encoded.isBlank() || encoded.length > maxBytes * 2) return null
            val raw = try {
                Base64.decode(encoded, Base64.DEFAULT)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (raw.isEmpty() || raw.size > maxBytes) return null
            onInlineBytes(raw.size)
            val mimeHint = trimmed.substring("data:".length).substringBefore(";")
            return if (preserveOriginal) fromBytes(raw, source, mimeHint, maxBytes).copy(preserveOriginal = true)
            else AgentModelImageEncoder.attachment(raw, source, mimeHint, maxInputBytes = maxBytes)
        }

        if (context != null) {
            val uri = Uri.parse(trimmed)
            if (uri.scheme == "content") {
                return readContentUri(context, uri, source, maxBytes)?.copy(preserveOriginal = preserveOriginal)
            }
            if (uri.scheme == "file") {
                val file = uri.path?.let(::File)
                return file?.takeIf(File::isFile)?.let { candidate ->
                    runCatching {
                        fromBytes(candidate.readBytesLimited(maxBytes), source, maxBytes = maxBytes).copy(preserveOriginal = preserveOriginal)
                    }.getOrNull()
                }
            }

            runCatching {
                val file = File(trimmed)
                if (file.isFile) {
                    return fromBytes(file.readBytesLimited(maxBytes), source, maxBytes = maxBytes).copy(preserveOriginal = preserveOriginal)
                }
            }
        }

        if (!trimmed.looksLikeBase64(maxBytes)) return null
        val decoded = try {
            Base64.decode(trimmed, Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size > maxBytes || !decoded.hasSupportedImageMagic()) return null
        onInlineBytes(decoded.size)
        return fromBytes(decoded, source, maxBytes = maxBytes).copy(preserveOriginal = preserveOriginal)
    }

    /**
     * 部分 ROM 的 Photo Picker 只实现 typed asset 或文件描述符读取。
     * 依次尝试标准流、typed asset 和文件描述符，避免选图成功后附件被静默丢弃。
     */
    private fun readContentUri(
        context: Context,
        uri: Uri,
        source: String,
        maxBytes: Int = configuredAgentImageByteLimit(),
    ): AgentToolProtocol.ModelImage? {
        val resolver = context.contentResolver
        val bytes = runCatching {
            resolver.openInputStream(uri)?.use { it.readBytesLimited(maxBytes) }
        }.getOrNull()?.takeIf(ByteArray::isNotEmpty)
            ?: runCatching {
                resolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.use { descriptor ->
                    descriptor.createInputStream().use { it.readBytesLimited(maxBytes) }
                }
            }.getOrNull()?.takeIf(ByteArray::isNotEmpty)
            ?: runCatching {
                resolver.openFileDescriptor(uri, "r")?.let { descriptor ->
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytesLimited(maxBytes) }
                }
            }.getOrNull()?.takeIf(ByteArray::isNotEmpty)
            ?: return null
        val mimeHint = runCatching { resolver.getType(uri) }.getOrNull().orEmpty()
        return runCatching {
            fromBytes(bytes, source, mimeHint, maxBytes)
        }.getOrNull()
    }

    /**
     * 为跨进程请求解析图片。远程 URL 与已有 data URL 直接保留；本地 URI/路径只读取元数据，
     * 正文稍后由 [io.github.mangi.nexo.agent.runtime.AgentRuntimeImageTransfer] 通过文件描述符传输。
     */
    fun fromTransferReference(
        context: Context?,
        value: String,
        source: String,
        maxBytes: Int = configuredAgentImageByteLimit(),
    ): AgentToolProtocol.ModelImage? {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return null
        if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("data:image/", ignoreCase = true)
        ) {
            return fromReference(context, trimmed, source, maxBytes = maxBytes)
        }
        if (context == null) return fromReference(null, trimmed, source, maxBytes = maxBytes)

        val uri = Uri.parse(trimmed)
        if (uri.scheme == "content") {
            return inspectContentUri(context, uri, trimmed, source, maxBytes)
        }
        if (uri.scheme == "file") {
            val path = uri.path ?: return null
            return inspectFile(File(path), trimmed, source, maxBytes)
        }
        val file = File(trimmed)
        if (file.isFile) return inspectFile(file, trimmed, source, maxBytes)
        return fromReference(context, trimmed, source, maxBytes = maxBytes)
    }

    private fun inspectContentUri(
        context: Context,
        uri: Uri,
        reference: String,
        source: String,
        maxBytes: Int = configuredAgentImageByteLimit(),
    ): AgentToolProtocol.ModelImage? = runCatching {
        val length = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.length
        } ?: -1L
        require(length <= maxBytes || length < 0L) { "图片文件过大：$length" }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        } ?: return@runCatching null
        val mime = options.outMimeType
            ?.takeIf { it.isNotBlank() }
            ?: context.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") }
            ?: "image/*"
        AgentToolProtocol.ModelImage(
            reference = reference,
            mimeType = mime,
            bytes = length.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: 0,
            width = options.outWidth.takeIf { it > 0 },
            height = options.outHeight.takeIf { it > 0 },
            source = source,
        )
    }.getOrNull()

    private fun inspectFile(
        file: File,
        reference: String,
        source: String,
        maxBytes: Int = configuredAgentImageByteLimit(),
    ): AgentToolProtocol.ModelImage? = runCatching {
        val length = file.length()
        require(file.isFile && length in 1..maxBytes.toLong()) { "图片文件不可读或过大" }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if ((options.outWidth <= 0 || options.outHeight <= 0) &&
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        ) {
            // Robolectric's native decoder does not consistently accept Windows drive paths.
            // Android takes the direct path above; this fallback also covers unusual providers.
            BitmapFactory.decodeByteArray(file.readBytesLimited(), 0, file.length().toInt(), options)
        }
        AgentToolProtocol.ModelImage(
            reference = reference,
            mimeType = options.outMimeType?.takeIf { it.isNotBlank() } ?: "image/*",
            bytes = length.toInt(),
            width = options.outWidth.takeIf { it > 0 },
            height = options.outHeight.takeIf { it > 0 },
            source = source,
        )
    }.getOrNull()

    private fun File.readBytesLimited(maxBytes: Int = configuredAgentImageByteLimit()): ByteArray {
        require(length() <= maxBytes.toLong()) { "图片文件过大：${length()}" }
        return readBytes()
    }

    private fun java.io.InputStream.readBytesLimited(maxBytes: Int = configuredAgentImageByteLimit()): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            total += read
            require(total <= maxBytes) { "图片数据过大：$total" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun String.looksLikeBase64(maxBytes: Int = configuredAgentImageByteLimit()): Boolean {
        if (length < 64 || length > maxBytes * 2) return false
        return all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' || it == '\n' || it == '\r' }
    }
}
