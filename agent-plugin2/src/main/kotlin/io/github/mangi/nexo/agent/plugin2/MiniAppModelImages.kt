package io.github.mangi.nexo.agent.plugin2

import android.util.Base64
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.util.Locale
import org.json.JSONObject

data class MiniAppModelGenerateRequest(
    val systemPrompt: String,
    val userPrompt: String,
    val images: List<AgentToolProtocol.ModelImage> = emptyList(),
    val maxTokens: Int = MiniAppModelImages.DEFAULT_MAX_TOKENS,
)

fun interface MiniAppVisionModelInvoker {
    suspend fun generate(
        request: MiniAppModelGenerateRequest,
        onChunk: (String) -> Unit,
    ): String
}

object MiniAppModelImages {
    const val DEFAULT_MAX_TOKENS = 4096
    const val MIN_MAX_TOKENS = 128
    const val MAX_OUTPUT_TOKENS = 8192
    private const val MAX_IMAGES_PER_REQUEST = 6
    private const val MAX_IMAGE_BASE64_CHARS = 4 * 1024 * 1024

    private val DATA_IMAGE_URI_PREFIX = Regex("^data:image/(?:png|jpeg|jpg|webp|gif);base64,", RegexOption.IGNORE_CASE)

    fun parseModelImages(params: JSONObject): List<AgentToolProtocol.ModelImage> {
        val rawItems = mutableListOf<Any?>()
        params.optJSONArray("images")?.let { arr ->
            require(arr.length() <= MAX_IMAGES_PER_REQUEST) { "单次最多附加 $MAX_IMAGES_PER_REQUEST 张图片" }
            for (i in 0 until arr.length()) rawItems += arr.opt(i)
        }
        if (rawItems.isEmpty() && params.has("image") && !params.isNull("image")) {
            rawItems += params.opt("image")
        }
        return rawItems.mapNotNull(::parseSingleImage)
    }

    private fun parseSingleImage(raw: Any?): AgentToolProtocol.ModelImage? {
        val (value, explicitMime) = when (raw) {
            is String -> raw.trim() to null
            is JSONObject -> {
                val dataUrl = raw.optString("dataUrl").ifBlank { raw.optString("url") }.trim()
                val base64 = raw.optString("base64").trim()
                val mime = raw.optString("mimeType").trim().takeIf(String::isNotBlank)
                (dataUrl.ifBlank { base64 }) to mime
            }
            else -> return null
        }
        if (value.isEmpty()) return null
        val normalizedRef: String
        val mimeType: String
        val approxBytes: Int
        val prefix = DATA_IMAGE_URI_PREFIX.find(value)
        if (prefix != null) {
            val b64Part = value.substring(prefix.range.last + 1)
            require(b64Part.isNotEmpty() && b64Part.length <= MAX_IMAGE_BASE64_CHARS) { "图片数据超出 3MB 安全上限" }
            mimeType = prefix.value.substringAfter(':').substringBefore(';').lowercase(Locale.ROOT)
            normalizedRef = "data:$mimeType;base64,$b64Part"
            approxBytes = (b64Part.length * 3) / 4
        } else {
            val compact = value.replace(Regex("\\s+"), "")
            require(compact.length <= MAX_IMAGE_BASE64_CHARS) { "图片 Base64 数据超出安全上限" }
            val decoded = try {
                Base64.decode(compact, Base64.DEFAULT)
            } catch (failure: IllegalArgumentException) {
                throw IllegalArgumentException("无效的图片 Base64 编码", failure)
            }
            require(decoded.isNotEmpty()) { "无效的图片 Base64 编码" }
            mimeType = explicitMime?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: sniffImageMime(decoded)
            normalizedRef = "data:$mimeType;base64,${Base64.encodeToString(decoded, Base64.NO_WRAP)}"
            approxBytes = decoded.size
        }
        return AgentToolProtocol.ModelImage(
            reference = normalizedRef,
            mimeType = mimeType,
            bytes = approxBytes,
            source = "plugin2_media",
            preserveOriginal = true,
        )
    }

    fun sniffImageMimeOrNull(bytes: ByteArray): String? = when {
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> "image/png"
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() -> "image/webp"
        bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() -> "image/gif"
        else -> null
    }

    private fun sniffImageMime(bytes: ByteArray): String = sniffImageMimeOrNull(bytes) ?: "image/jpeg"
}
