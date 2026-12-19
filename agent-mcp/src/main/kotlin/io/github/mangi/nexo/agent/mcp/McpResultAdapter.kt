package io.github.mangi.nexo.agent.mcp

import android.util.Base64
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.McpProtocolMode
import org.json.JSONArray
import org.json.JSONObject

class McpResultAdapter(private val snapshot: McpRunDirectory) {
    fun adaptResult(tool: McpRunTool, result: JSONObject, protocolVersion: String?): AgentToolProtocol.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "MCP 补充输入未完成：协议适配未取得可恢复结果，请查看该运行的追问记录",
            )
        }
        if (protocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val images = mutableListOf<AgentToolProtocol.ModelImage>()
        val files = mutableListOf<AgentToolProtocol.ToolFile>()
        var fileBytes = 0L
        fun attachment(name: String, mime: String, bytes: ByteArray): Boolean {
            if (result.optBoolean("isError", false) || files.size >= 8 || bytes.isEmpty() || bytes.size > 8 * 1024 * 1024 || fileBytes + bytes.size > 16 * 1024 * 1024) return false
            files += AgentToolProtocol.ToolFile(name, mime.take(120), bytes); fileBytes += bytes.size; return true
        }
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optString("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val decoded = if (data.length <= MAX_IMAGE_BYTES * 2) runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() else null
                    val bytes = decoded?.size
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentToolProtocol.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                    attachment("image-${index + 1}." + when (mimeType) { "image/jpeg" -> "jpg"; "image/webp" -> "webp"; "image/png" -> "png"; else -> "bin" }, mimeType, decoded)
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val binary = resource?.optString("blob")?.takeIf { it.isNotBlank() && it.length <= 12 * 1024 * 1024 }
                    val embedded = if (binary != null) runCatching { Base64.decode(binary, Base64.DEFAULT) }.getOrNull()
                        else (resource?.opt("text") as? String)?.toByteArray(Charsets.UTF_8)?.takeIf { it.size <= 8 * 1024 * 1024 }
                    val saved = embedded != null && attachment(resource?.optString("uri").orEmpty().substringAfterLast('/').ifBlank { "resource-${index + 1}" },
                        resource?.optString("mimeType").orEmpty().ifBlank { if (binary == null) "text/plain" else "application/octet-stream" }, embedded)
                    val resourceText = resource?.optString("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (!saved && (resource?.has("blob") == true || resourceText.isNotBlank())) {
                        omittedItems += 1
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optString("name").ifBlank { item.optString("title") }
                        val reader = snapshot.tools.firstOrNull { it.resourceReader && it.server.id == tool.server.id }?.modelName
                        val rendered = (if (label.isBlank()) uri else "$label: $uri") +
                            reader?.let { "\n读取并归档该资源请显式调用 $it，uri 参数使用上述地址。" }.orEmpty()
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> {
                    val mime = item.optString("mimeType")
                    val data = item.optString("data")
                    val bytes = if (mime.startsWith("audio/") && data.length <= 12 * 1024 * 1024) runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() else null
                    if (bytes == null || !attachment("audio-${index + 1}." + when (mime) { "audio/wav" -> "wav"; "audio/mpeg" -> "mp3"; "audio/ogg" -> "ogg"; else -> "bin" }, mime, bytes)) omittedItems++
                }
                else -> omittedItems += 1
            }
        }
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentToolProtocol.ToolResult(
            content = payload.toString(),
            images = images,
            sensitive = true,
            files = files,
        )
    }

    fun failure(code: String, message: String, outcomeUnknown: Boolean = false): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .apply { if (outcomeUnknown) put("outcome_unknown", true) }
                .toString(),
            sensitive = true,
        )

    private fun String.takeUtf8Bytes(maxBytes: Int): String {
        if (toByteArray().size <= maxBytes) return this
        var low = 0
        var high = length
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
        }
        // A prefix ending between the UTF-16 units of a scalar cannot be serialized intact.
        if (low > 0 && low < length && this[low - 1].isHighSurrogate() && this[low].isLowSurrogate()) low--
        return substring(0, low)
    }

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    }
}
