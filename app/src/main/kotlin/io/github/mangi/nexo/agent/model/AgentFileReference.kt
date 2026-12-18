package io.github.mangi.nexo.agent.model

typealias AgentFileReferenceKind = io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
typealias AgentFileReference = io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
internal typealias AgentFileReferencePrompt = AgentModelFileReferencePrompt

internal object AgentFileReferencePolicy {
    fun canSend(
        references: List<AgentFileReference>,
        terminalToolsEnabled: Boolean,
    ): Boolean = AgentModelFileReferencePolicy.canSend(references, terminalToolsEnabled)

    fun titleSource(
        request: String,
        references: List<AgentFileReference>,
    ): String = AgentModelFileReferencePolicy.titleSource(request, references)
}

/** 生成并解析 Nexo 自己写入用户消息的本地路径上下文。 */
internal object AgentFileReferencePromptCodec {
    fun format(
        request: String,
        references: List<AgentFileReference>,
    ): String = AgentModelFileReferencePromptCodec.format(request, references)

    fun parse(content: String): AgentFileReferencePrompt = AgentModelFileReferencePromptCodec.parse(content)
}

internal fun String.hasUnsupportedControlCharacter(): Boolean =
    AgentModelFileReferencePolicy.hasUnsupportedControlCharacter(this)
