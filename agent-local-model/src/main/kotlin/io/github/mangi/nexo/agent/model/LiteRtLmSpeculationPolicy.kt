package io.github.mangi.nexo.agent.model

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.SpeculativeDecodingMode.ADAPTIVE
import com.google.ai.edge.litertlm.SpeculativeDecodingMode.OFF
import org.json.JSONArray

/** Uses the per-instance 0.19.1 config, not ExperimentalFlags. */
object LiteRtLmSpeculationPolicy {
    fun engineMode(
        backend: Backend,
        visionBackend: Backend?,
        supportsMtp: () -> Boolean,
    ): SpeculativeDecodingMode {
        if (backend !is Backend.GPU || visionBackend != null) return OFF
        return try {
            if (supportsMtp()) ADAPTIVE else OFF
        } catch (_: LiteRtLmJniException) {
            // A bundle that cannot be inspected can still try the existing plain path.
            OFF
        }
    }

    fun bundleSupportsMtp(modelPath: String): Boolean = ModelInfo.from(modelPath).use { info ->
        info is ModelInfo.Llm && info.hasSpeculativeDecodingSupport() &&
            info.inputModalities().text && BackendType.GPU in info.supportedBackends(Modality.TEXT)
    }

    /** Check before the local tool protocol turns tool messages into text. */
    fun isPlainTextChat(isChat: Boolean, tools: JSONArray, messages: JSONArray): Boolean {
        if (!isChat || tools.length() != 0 || messages.length() == 0) return false
        return isConversationalTurnEligible(true, messages)
    }

    /**
     * Enables MTP speculative decoding on text turns that do not contain historical tool calls or
     * multimodal attachments, even when tool declarations are present in the static prompt.
     */
    fun isConversationalTurnEligible(isChat: Boolean, messages: JSONArray): Boolean {
        if (!isChat || messages.length() == 0) return false
        return (0 until messages.length()).all { index ->
            val message = messages.optJSONObject(index) ?: return@all false
            message.optString("role") in textRoles &&
                (message.isNull("tool_calls") || message.optJSONArray("tool_calls")?.length() == 0) &&
                message.isNull("function_call") && isTextContent(message.opt("content"))
        }
    }

    private val textRoles = setOf("system", "user", "assistant")
    private val textPartTypes = setOf("text", "input_text", "output_text")

    private fun isTextContent(content: Any?): Boolean = when (content) {
        is String -> true
        is JSONArray -> (0 until content.length()).all { index ->
            val part = content.optJSONObject(index) ?: return@all false
            part.optString("type") in textPartTypes && part.opt("text") is String
        }
        else -> false
    }

    fun conversationMode(
        engineMode: SpeculativeDecodingMode,
        plainTextChat: Boolean,
        thinking: Boolean,
        hasImages: Boolean,
    ): SpeculativeDecodingMode = if (plainTextChat && !thinking && !hasImages) engineMode else OFF

    /** Only use before generation, when JNI creation failed without returning a handle. */
    fun <T> createWithFallback(
        preferred: SpeculativeDecodingMode,
        create: (SpeculativeDecodingMode) -> T,
    ): Pair<T, SpeculativeDecodingMode> = try {
        create(preferred) to preferred
    } catch (failure: LiteRtLmJniException) {
        if (preferred == OFF) throw failure
        try {
            create(OFF) to OFF
        } catch (fallback: LiteRtLmJniException) {
            fallback.addSuppressed(failure)
            throw fallback
        }
    }
}
