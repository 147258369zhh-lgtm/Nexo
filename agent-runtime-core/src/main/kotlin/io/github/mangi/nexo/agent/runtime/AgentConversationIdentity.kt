package io.github.mangi.nexo.agent.runtime

import java.security.MessageDigest

/** 入口、归档与浏览器共同使用的会话身份；外部归档标识保持已发布算法不变。 */
object AgentConversationIdentity {
    const val EXTERNAL_ARCHIVE_PREFIX = "archive-"
    // Earlier local databases may contain assistant IDs derived with this namespace.
    private const val PERSISTED_VOICE_ARCHIVE_NAMESPACE = "eta_voice"

    fun fromHandoff(handoff: AgentRuntimeWire.EntryHandoff?, fallbackRunId: String): String {
        RuntimeDirectMediaActions.subject(handoff)?.let {
            return if (it.kind == io.github.mangi.nexo.data.model.ConversationSubject.Kind.CHAT) it.id else it.key
        }
        if (handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            AgentUiHandoffPayload.from(handoff.payload).conversationId.takeIf(String::isNotBlank)?.let { return it }
        } else if (handoff != null) {
            AgentExternalArchivePayload.from(handoff.payload)?.let { payload ->
                return archiveConversationId(handoff.source, payload.conversationKey)
            }
        }
        return "run:$fallbackRunId"
    }

    fun archiveConversationId(source: String, conversationKey: String): String {
        val prefix = if (source == AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE) "assistant-" else EXTERNAL_ARCHIVE_PREFIX
        return digestId(prefix, source, conversationKey)
    }

    /** Candidate IDs in preference order for this app's saved conversations. */
    fun storedArchiveConversationIds(source: String, conversationKey: String): List<String> {
        val primary = archiveConversationId(source, conversationKey)
        if (source != AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE) return listOf(primary)
        return listOf(primary, digestId("assistant-", PERSISTED_VOICE_ARCHIVE_NAMESPACE, conversationKey))
    }

    fun sourceFromStoredArchive(source: String): String =
        if (source == PERSISTED_VOICE_ARCHIVE_NAMESPACE) AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE else source

    private fun digestId(prefix: String, identityNamespace: String, conversationKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$identityNamespace:$conversationKey".toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
        return prefix + digest
    }
}
