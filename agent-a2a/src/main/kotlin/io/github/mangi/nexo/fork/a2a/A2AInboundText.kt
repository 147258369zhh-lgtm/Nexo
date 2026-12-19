package io.github.mangi.nexo.fork.a2a

object A2AInboundText {
    private const val MAX_PROMPT_CHARS = 32_000
    private const val MAX_IDENTIFIER_CHARS = 256

    fun extractPrompt(message: A2AMessage): String = extractText(message).also {
        if (it.isBlank()) throw A2AProtocolException("The inbound message contains no text")
    }

    fun extractText(message: A2AMessage): String {
        val textParts = message.parts.mapNotNull(A2APart::text)
        if (message.parts.any { it.raw != null || it.url != null || it.data != null }) {
            throw A2AProtocolException("The current inbound endpoint accepts text parts only")
        }
        return textParts.joinToString("\n").trim().also {
            if (it.length > MAX_PROMPT_CHARS) {
                throw A2AProtocolException("Prompt exceeds $MAX_PROMPT_CHARS characters")
            }
        }
    }

    fun validateIdentifier(value: String, field: String) {
        if (value.isBlank() || value.length > MAX_IDENTIFIER_CHARS || value.any(Char::isISOControl)) {
            throw A2AProtocolException("Invalid $field")
        }
    }

    fun String.toTaskState(): A2ATaskState =
        A2ATaskState.entries.firstOrNull { it.name == this } ?: A2ATaskState.FAILED
}
