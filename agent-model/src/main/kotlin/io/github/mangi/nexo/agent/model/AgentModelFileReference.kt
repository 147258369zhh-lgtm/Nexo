package io.github.mangi.nexo.agent.model

typealias AgentFileReferenceKind = io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
typealias AgentFileReference = io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference

data class AgentModelFileReferencePrompt(
    val request: String,
    val references: List<AgentFileReference>,
)

object AgentModelFileReferencePolicy {
    fun hasUnsupportedControlCharacter(value: String): Boolean =
        value.any { it == '\u0000' || it == '\r' || it == '\n' || it.isISOControl() }

    fun canSend(
        references: List<AgentFileReference>,
        terminalToolsEnabled: Boolean,
    ): Boolean = references.isEmpty() || terminalToolsEnabled

    fun titleSource(
        request: String,
        references: List<AgentFileReference>,
    ): String = request.ifBlank { references.firstOrNull()?.displayName.orEmpty() }
}

/** 生成并解析 Nexo 自己写入用户消息的本地路径上下文。 */
object AgentModelFileReferencePromptCodec {
    private const val FILES_HEADER = "# Files mentioned by the user:"
    private const val REQUEST_HEADER = "## My request:"
    private const val ENTRY_PREFIX = "## "
    private const val SOURCE_URI_PREFIX = "Source URI: "

    fun format(
        request: String,
        references: List<AgentFileReference>,
    ): String {
        val uniqueReferences = references.distinctBy { it.absolutePath }
        if (uniqueReferences.isEmpty()) return request

        return buildString {
            appendLine(FILES_HEADER)
            appendLine()
            uniqueReferences.forEachIndexed { index, reference ->
                if (index > 0) appendLine()
                append(ENTRY_PREFIX)
                append(reference.displayLabel)
                append(": ")
                appendLine(reference.absolutePath)
                reference.sourceUri?.takeIf(::isSourceUri)?.let { appendLine(SOURCE_URI_PREFIX + it) }
            }
            appendLine()
            append(REQUEST_HEADER)
            if (request.isNotEmpty()) {
                appendLine()
                append(request)
            }
        }
    }

    fun parse(content: String): AgentModelFileReferencePrompt {
        val prefix = "$FILES_HEADER\n\n"
        if (!content.startsWith(prefix)) {
            return AgentModelFileReferencePrompt(request = content, references = emptyList())
        }
        val requestDelimiter = "\n\n$REQUEST_HEADER"
        val requestHeaderIndex = content.indexOf(requestDelimiter, startIndex = prefix.length)
        if (requestHeaderIndex < 0) {
            return AgentModelFileReferencePrompt(request = content, references = emptyList())
        }

        val entriesText = content.substring(prefix.length, requestHeaderIndex)
        val references = entriesText
            .split("\n\n")
            .mapNotNull(::parseReference)
        if (references.isEmpty() || references.size != entriesText.split("\n\n").size) {
            return AgentModelFileReferencePrompt(request = content, references = emptyList())
        }

        val requestStart = requestHeaderIndex + requestDelimiter.length
        val request = when {
            requestStart == content.length -> ""
            content.getOrNull(requestStart) == '\n' -> content.substring(requestStart + 1)
            else -> return AgentModelFileReferencePrompt(request = content, references = emptyList())
        }
        return AgentModelFileReferencePrompt(
            request = request,
            references = references.distinctBy { it.absolutePath },
        )
    }

    private fun parseReference(entry: String): AgentFileReference? {
        val line = entry.substringBefore('\n')
        val sourceUri = if ('\n' in entry) {
            val info = entry.substringAfter('\n')
            if (!info.startsWith(SOURCE_URI_PREFIX)) return null
            info.removePrefix(SOURCE_URI_PREFIX).takeIf(::isSourceUri) ?: return null
        } else null
        if (!line.startsWith(ENTRY_PREFIX)) return null
        val body = line.removePrefix(ENTRY_PREFIX)
        val delimiterIndex = body.lastIndexOf(": /")
        if (delimiterIndex <= 0) return null
        val rawLabel = body.substring(0, delimiterIndex)
        val absolutePath = body.substring(delimiterIndex + 2)
        val isDirectory = rawLabel.endsWith('/')
        val displayName = rawLabel.removeSuffix("/")
        if (
            displayName.isBlank() ||
            displayName.hasUnsupportedControlCharacter() ||
            !absolutePath.startsWith('/') ||
            absolutePath.hasUnsupportedControlCharacter()
        ) {
            return null
        }
        return AgentFileReference(
            displayName = displayName,
            absolutePath = absolutePath,
            kind = if (isDirectory) AgentFileReferenceKind.Directory else AgentFileReferenceKind.File,
            sourceUri = sourceUri,
        )
    }

    private fun isSourceUri(uri: String) = uri.startsWith("content://") && !uri.hasUnsupportedControlCharacter()

    private val AgentFileReference.displayLabel: String
        get() = displayName + if (kind == AgentFileReferenceKind.Directory) "/" else ""
}

fun String.hasUnsupportedControlCharacter(): Boolean =
    AgentModelFileReferencePolicy.hasUnsupportedControlCharacter(this)

