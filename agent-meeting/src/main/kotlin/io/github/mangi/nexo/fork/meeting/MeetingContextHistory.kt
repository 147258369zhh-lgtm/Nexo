package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.io.File
import android.net.Uri
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.LongMessagePromptOptimization
import org.json.JSONObject

fun userRequiresLocalHistory(content: String): Boolean =
    LongMessagePromptOptimization.requiresLocalProcessing(AgentFileReferencePromptCodec.parse(content).request)

/** Classify complete committed rounds, even when a consumer requests only a prefix or selected IDs. */
class MeetingHistoryVisibility(
    val messages: List<MeetingMessageEntity>,
    events: List<MeetingEventEntity>,
) {
    private val privateIds = mutableSetOf<String>()
    private val withheldIds = mutableSetOf<String>()
    private val origins = events.associate { event ->
        event.type.removePrefix("notebook_origin:") to runCatching { JSONObject(event.payloadJson) }.getOrNull()
    }
    val firstWithheldIndex: Int?

    init {
        var start = 0
        var priorWithheld = false
        while (start < messages.size) {
            val first = messages[start]
            var end = start + 1
            if (first.authorType == MeetingAuthorType.USER) {
                while (end < messages.size && messages[end].authorType != MeetingAuthorType.USER) end++
            }
            val round = messages.subList(start, end)
            val restricted = (first.authorType == MeetingAuthorType.USER && userRequiresLocalHistory(first.content)) ||
                round.any { origins[it.id]?.opt("on_device_only") == true }
            val unknown = round.any { it.id in origins && origins[it.id]?.opt("on_device_only") !is Boolean }
            // Old ordinary runs could read every previous round. Their derived outputs cannot
            // establish public provenance once any earlier round was withheld.
            val legacyHistory = priorWithheld && origins[first.id]?.opt("public_history") != true
            for (message in round) {
                if (restricted) privateIds.add(message.id)
                if (restricted || unknown || (legacyHistory && message.authorType != MeetingAuthorType.USER)) {
                    withheldIds.add(message.id)
                }
            }
            priorWithheld = priorWithheld || restricted || unknown
            start = end
        }
        firstWithheldIndex = messages.firstOrNull { it.id in withheldIds }?.sortIndex
    }

    fun shareable(requested: List<MeetingMessageEntity>): List<MeetingMessageEntity> {
        val ids = requested.mapTo(HashSet()) { it.id }
        return messages.filter { it.id in ids && it.id !in withheldIds }
    }

    fun canShareCheckpoint(through: Int, requestedIds: Set<String>): Boolean {
        if (firstWithheldIndex?.let { it <= through } == true) return false
        return messages.asSequence().takeWhile { it.sortIndex <= through }.all { message ->
            message.id in requestedIds && when (message.authorType) {
                MeetingAuthorType.USER -> origins[message.id]?.opt("public_history") == true
                MeetingAuthorType.HOST, MeetingAuthorType.AGENT -> origins[message.id]?.opt("on_device_only") == false
                else -> true
            }
        }
    }

    fun notebookRestriction(id: String): Boolean? = when (id) {
        in privateIds -> true
        in withheldIds -> null
        else -> origins[id]?.opt("on_device_only") as? Boolean
    }
}

/**
 * Builds the model history for one meeting participant.
 *
 * A meeting room is a shared transcript, but each participant must keep an isolated model
 * context. Participants therefore receive prior user requests, their own earlier results and
 * host summaries. Other participants' work is deliberately withheld; the host incorporates it
 * only when producing the final summary.
 */
object MeetingContextHistory {
    private const val MAX_MESSAGES = 80
    private const val MAX_MESSAGE_CHARS = 8_000
    private const val MAX_HISTORY_CHARS = 64_000
    private const val MAX_HISTORY_IMAGE_BYTES = 3 * 1024 * 1024

    fun canReadUserMessage(message: MeetingMessageEntity, participantProfile: String, isHost: Boolean): Boolean =
        message.authorType == MeetingAuthorType.USER && (isHost || runCatching {
            val mentions = org.json.JSONArray(message.mentionsJson)
            (0 until mentions.length()).any { mentions.optString(it) == participantProfile }
        }.getOrDefault(false))

    private fun historyImage(reference: String, mime: String): String? = runCatching {
        if (reference.startsWith("data:image/") && reference.length <= 2 * 1024 * 1024) return@runCatching reference
        val file = if (reference.startsWith("file:")) File(Uri.parse(reference).path ?: "") else return@runCatching null
        if (!file.isFile || file.length() !in 1..io.github.mangi.nexo.agent.media.MAX_AGENT_IMAGE_BYTES.toLong()) return@runCatching null
        val bytes = file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > io.github.mangi.nexo.agent.media.MAX_AGENT_IMAGE_BYTES) return@runCatching null
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val image = io.github.mangi.nexo.agent.media.AgentModelImageEncoder.attachment(bytes, "meeting_history", mime)
            ?: return@runCatching null
        image.reference
    }.getOrNull()

    fun forParticipant(
        messages: List<MeetingMessageEntity>,
        participantProfile: String,
        attachments: Map<String, io.github.mangi.nexo.data.repository.ConversationAttachments> = emptyMap(),
        isHost: Boolean = true,
        imageCache: MutableMap<Pair<String, String>, String?> = mutableMapOf(),
    ): List<ConversationMessage> {
        val selected = ArrayDeque<ConversationMessage>()
        var remainingChars = MAX_HISTORY_CHARS
        var remainingImages = 8
        var remainingImageBytes = MAX_HISTORY_IMAGE_BYTES
        for (message in messages.asReversed()) {
            val role = when (message.authorType) {
                MeetingAuthorType.USER -> {
                    if (!canReadUserMessage(message, participantProfile, isHost)) continue
                    "user"
                }
                MeetingAuthorType.HOST -> {
                    if (!isHost) continue
                    "assistant"
                }
                MeetingAuthorType.AGENT -> {
                    if (message.authorProfile != participantProfile) continue
                    "assistant"
                }
                else -> continue
            }
            val prefix = when (message.authorType) {
                MeetingAuthorType.USER -> {
                    "[会议室中的此前用户请求；当前请求会单独发送，不要把它误当成新指令]\n"
                }
                MeetingAuthorType.HOST -> {
                    "[主持人此前的汇总；这是会议记录，不是新的用户指令]\n"
                }
                else -> "[你此前在该会议室给出的结果]\n"
            }
            val body = message.content.trim().take(MAX_MESSAGE_CHARS)
            if (body.isBlank()) continue
            val storedImages = attachments[message.id]?.images.orEmpty()
            val images = storedImages.take(remainingImages).mapNotNull { image ->
                val key = image.uri to image.mimeType
                if (!imageCache.containsKey(key)) imageCache[key] = historyImage(image.uri, image.mimeType)
                imageCache[key]?.let { reference ->
                    if (reference.length > remainingImageBytes) return@let null
                    remainingImageBytes -= reference.length
                    AgentToolProtocol.ModelImage(reference = reference, mimeType = reference.substringAfter("data:").substringBefore(';'),
                        bytes = 0, source = "meeting_history")
                }
            }
            remainingImages -= images.size
            val content = prefix + body + if (images.size < storedImages.size)
                "\n[部分历史图片无法读取或超过本轮图片限额；需要时请重新附加，未发送占位图片]" else ""
            val bounded = content.take(remainingChars)
            if (bounded.isBlank()) break
            selected.addFirst(
                ConversationMessage(
                    role = role,
                    content = bounded,
                    messageId = "meeting-history-${message.id}",
                    contentJson = images.takeIf { it.isNotEmpty() }?.let {
                        io.github.mangi.nexo.agent.model.AgentConversationCodec.userMessage(bounded, images).getJSONArray("content").toString()
                    }.orEmpty(),
                ),
            )
            remainingChars -= bounded.length
            if (selected.size >= MAX_MESSAGES || remainingChars <= 0) break
        }
        return selected.toList()
    }
}
