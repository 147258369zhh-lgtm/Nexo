package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.storage.MediaArtifactStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adapts persisted conversation history when replaying into a newly selected model/provider:
 * 1. Re-materializes recent durable image references (user uploads & DirectMedia/model outputs)
 *    for vision-capable models so switching models never blinds the next model to prior visuals.
 * 2. Strips foreign `reasoning_content` emitted by a different model/provider.
 * 3. Gracefully downgrades historical tool_calls/tool turns into readable plain-text context when
 *    the target model does not support tools (or simpleChat is active).
 */
internal object CrossModelHistoryAdapter {
    private const val MAX_HYDRATED_HISTORY_IMAGES = 4
    private const val HISTORICAL_IMAGE_TARGET_BYTES = 320 * 1024
    private const val IMAGE_OMITTED_MARKER = "[图片观察已在当前回合使用，未写入持久会话]"

    fun modelKey(config: AgentModelClient.ModelConfig): String =
        "${config.providerId.trim()}:${config.model.trim()}"

    fun hydrateReference(context: Context, ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
        val resolvedRef = when {
            trimmed.startsWith("artifact://", ignoreCase = true) -> {
                val artifactId = trimmed.removePrefix("artifact://").trim()
                if (artifactId.isEmpty()) return null
                NexoArtifactAccess(context).readableUri(artifactId) ?: return null
            }
            MediaArtifactStore.isMediaRef(trimmed) -> {
                MediaArtifactStore.resolveToFile(context, trimmed)?.toURI()?.toString() ?: return null
            }
            else -> trimmed
        }
        return runCatching {
            val encoded = AgentImageCodec.fromReference(
                context = context,
                value = resolvedRef,
                source = "history_image",
                preserveOriginal = false,
            ) ?: return@runCatching null
            // Keep historical image payloads compact so multi-turn vision context stays within limits.
            if (encoded.bytes > HISTORICAL_IMAGE_TARGET_BYTES && encoded.reference.startsWith("data:", true)) {
                val base64 = encoded.reference.substringAfter("base64,", "")
                if (base64.isNotBlank()) {
                    val rawBytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    AgentImageCodec.fromAttachmentBytes(
                        bytes = rawBytes,
                        source = "history_image",
                        mimeHint = encoded.mimeType,
                        targetBytes = HISTORICAL_IMAGE_TARGET_BYTES,
                    ).reference
                } else encoded.reference
            } else {
                encoded.reference
            }
        }.getOrNull()
    }

    fun adaptHistoryMessages(
        history: List<AgentModelClient.ConversationMessage>,
        config: AgentModelClient.ModelConfig,
        simpleChat: Boolean,
        hydrateHistoricalImage: ((String) -> String?)? = null,
    ): List<JSONObject> {
        if (history.isEmpty()) return emptyList()
        val currentKey = modelKey(config)
        val downgradeTools = simpleChat || !config.supportsTools
        val allowVisionHydration = config.supportsImageInput && hydrateHistoricalImage != null

        // Select up to MAX_HYDRATED_HISTORY_IMAGES from the most recent turns carrying imageRefs.
        val selectedRefsByIndex = mutableMapOf<Int, List<String>>()
        if (allowVisionHydration) {
            var remaining = MAX_HYDRATED_HISTORY_IMAGES
            for (idx in history.indices.reversed()) {
                if (remaining <= 0) break
                val refs = history[idx].imageRefs.filter { it.isNotBlank() && !it.startsWith("data:", true) }
                if (refs.isNotEmpty()) {
                    val chosen = refs.take(remaining)
                    selectedRefsByIndex[idx] = chosen
                    remaining -= chosen.size
                }
            }
        }

        val out = mutableListOf<JSONObject>()
        var index = 0
        while (index < history.size) {
            val item = history[index]
            if (downgradeTools && item.role == "assistant" && item.toolCallsJson.isNotBlank()) {
                val summaryLines = mutableListOf<String>()
                val assistantText = extractPlainText(item)
                if (assistantText.isNotBlank()) summaryLines += assistantText
                val calls = runCatching { JSONArray(item.toolCallsJson) }.getOrNull()
                val callNames = buildList {
                    if (calls != null) {
                        for (c in 0 until calls.length()) {
                            val fn = calls.optJSONObject(c)?.optJSONObject("function")
                            val name = fn?.optString("name").orEmpty()
                            if (name.isNotBlank()) add(name)
                        }
                    }
                }
                if (callNames.isNotEmpty()) {
                    summaryLines += "[历史工具调用：${callNames.joinToString("、")}]"
                }
                var cursor = index + 1
                while (cursor < history.size && history[cursor].role == "tool") {
                    val toolText = extractPlainText(history[cursor]).trim().take(600)
                    if (toolText.isNotBlank()) {
                        summaryLines += "[历史工具结果] $toolText"
                    }
                    cursor++
                }
                val merged = summaryLines.joinToString("\n").trim()
                if (merged.isNotBlank()) {
                    out += JSONObject().put("role", "assistant").put("content", merged)
                }
                index = cursor
                continue
            }
            if (downgradeTools && item.role == "tool") {
                val toolText = extractPlainText(item).trim().take(600)
                if (toolText.isNotBlank()) {
                    out += JSONObject().put("role", "assistant").put("content", "[历史工具结果] $toolText")
                }
                index++
                continue
            }

            val obj = runCatching { AgentConversationCodec.toJsonObject(item) }.getOrNull()
            if (obj == null) {
                index++
                continue
            }

            // Strip foreign reasoning_content when switching models/providers or when thinking is off.
            if (obj.has("reasoning_content")) {
                val foreignModel = item.sourceModelKey.isNotBlank() && item.sourceModelKey != currentKey
                val incompatibleProvider = config.providerType != ProviderTypes.OPENAI_COMPATIBLE || !config.thinkingEnabled
                if (foreignModel || incompatibleProvider) {
                    obj.remove("reasoning_content")
                }
            }

            val refsToHydrate = selectedRefsByIndex[index].orEmpty()
            val hydratedUrls = if (refsToHydrate.isNotEmpty() && hydrateHistoricalImage != null) {
                refsToHydrate.mapNotNull { ref -> runCatching { hydrateHistoricalImage(ref) }.getOrNull() }
                    .filter { it.startsWith("data:image/", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
            } else {
                emptyList()
            }

            if (hydratedUrls.isNotEmpty() && item.role == "user") {
                injectImagesIntoUserMessage(obj, hydratedUrls)
                out += obj
            } else {
                out += obj
                // Protocols reject image_url blocks inside role="assistant"; surface generated
                // visual artifacts via an explicit observation user block right after the reply.
                if (hydratedUrls.isNotEmpty() && item.role == "assistant") {
                    val obsContent = JSONArray().put(
                        JSONObject().put("type", "text").put("text", "[上一回合生成的图片参考，供后续视觉理解使用]"),
                    )
                    hydratedUrls.forEach { url ->
                        obsContent.put(
                            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)),
                        )
                    }
                    out += JSONObject()
                        .put("role", "user")
                        .put("_nexo_observation", true)
                        .put("content", obsContent)
                }
            }
            index++
        }
        return out
    }

    private fun injectImagesIntoUserMessage(message: JSONObject, imageUrls: List<String>) {
        val existing = message.opt("content")
        val contentArray = JSONArray()
        when (existing) {
            is JSONArray -> {
                for (i in 0 until existing.length()) {
                    val part = existing.optJSONObject(i) ?: continue
                    if (part.optString("type") == "text" && part.optString("text").trim() == IMAGE_OMITTED_MARKER) {
                        continue
                    }
                    contentArray.put(part)
                }
            }
            is String -> {
                val cleaned = existing.replace(IMAGE_OMITTED_MARKER, "").trim()
                contentArray.put(JSONObject().put("type", "text").put("text", cleaned))
            }
            else -> {
                contentArray.put(JSONObject().put("type", "text").put("text", ""))
            }
        }
        if (contentArray.length() == 0) {
            contentArray.put(JSONObject().put("type", "text").put("text", "[历史图片]"))
        }
        imageUrls.forEach { url ->
            contentArray.put(
                JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)),
            )
        }
        message.put("content", contentArray)
    }

    private fun extractPlainText(message: AgentModelClient.ConversationMessage): String {
        if (message.content.isNotBlank()) return message.content
        if (message.contentJson.isBlank()) return ""
        val parsed = runCatching { JSONArray(message.contentJson) }.getOrNull() ?: return message.contentJson
        return buildString {
            for (i in 0 until parsed.length()) {
                val item = parsed.optJSONObject(i) ?: continue
                val text = item.optString("text")
                if (text.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(text)
                }
            }
        }
    }
}
