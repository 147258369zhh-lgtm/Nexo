package io.github.mangi.nexo.fork.a2a

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

data class ImInboundHttpRequest(
    val headers: Map<String, String> = emptyMap(),
    val body: String,
    val receivedAtEpochSeconds: Long = System.currentTimeMillis() / 1_000L,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.trim()
}

data class ImInboundMessage(
    val channel: ImGatewayChannel,
    val senderId: String,
    val chatId: String,
    val messageId: String,
    val text: String,
    val timestampSeconds: Long,
    val nonce: String,
)

sealed interface ImAdapterParseResult {
    data class Challenge(val responseJson: String, val contentType: String = "application/json") : ImAdapterParseResult
    data class Message(val message: ImInboundMessage) : ImAdapterParseResult
    data class Ignored(val reason: String) : ImAdapterParseResult
    data class Rejected(val httpStatus: Int, val errorCode: String, val message: String) : ImAdapterParseResult
}

data class ImOutboundPayload(
    val contentType: String = "application/json",
    val bodyJson: String,
)

interface ImChannelAdapter {
    val channel: ImGatewayChannel
    fun parseAndVerify(
        request: ImInboundHttpRequest,
        secret: String?,
        clockSeconds: Long = request.receivedAtEpochSeconds,
    ): ImAdapterParseResult

    fun formatReply(
        chatId: String,
        replyToMessageId: String? = null,
        text: String,
        title: String? = null,
    ): ImOutboundPayload
}

object ImSignatureCrypto {
    private const val HMAC_SHA256 = "HmacSHA256"

    fun sha256Hex(payload: String): String =
        MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8)).toLowerHex()

    fun hmacSha256Hex(secret: String, payload: String): String {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_SHA256))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).toLowerHex()
    }

    fun constantTimeEquals(expected: String, actual: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))

    private fun ByteArray.toLowerHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * Feishu / Lark event & bot adapter:
 * - Verifies `url_verification` challenge with verification token.
 * - Verifies `X-Lark-Signature` = `SHA-256(timestamp + nonce + secret + rawBody)` (±300s skew)
 *   or header/body `token` when signature headers are absent.
 */
class FeishuImAdapter(
    private val maxSkewSeconds: Long = ImReplayNonceCache.DEFAULT_WINDOW_SECONDS,
) : ImChannelAdapter {
    override val channel: ImGatewayChannel = ImGatewayChannel.FEISHU

    override fun parseAndVerify(
        request: ImInboundHttpRequest,
        secret: String?,
        clockSeconds: Long,
    ): ImAdapterParseResult {
        val expectedSecret = secret?.trim().orEmpty()
        if (expectedSecret.isEmpty()) {
            return ImAdapterParseResult.Rejected(503, "IM_SECRET_NOT_CONFIGURED", "Feishu secret not configured")
        }
        val root = runCatching { JSONObject(request.body) }.getOrNull()
            ?: return ImAdapterParseResult.Rejected(400, "FEISHU_INVALID_JSON", "Malformed Feishu payload")

        if (root.optString("type") == "url_verification") {
            val token = root.optString("token").trim()
            val challenge = root.optString("challenge").trim()
            if (token.isEmpty() || !ImSignatureCrypto.constantTimeEquals(expectedSecret, token)) {
                return ImAdapterParseResult.Rejected(401, "FEISHU_INVALID_TOKEN", "Feishu challenge token mismatch")
            }
            if (challenge.isEmpty()) {
                return ImAdapterParseResult.Rejected(400, "FEISHU_MISSING_CHALLENGE", "Feishu challenge missing")
            }
            return ImAdapterParseResult.Challenge(JSONObject().put("challenge", challenge).toString())
        }

        val headerSig = request.header(HEADER_SIGNATURE)
        val headerTs = request.header(HEADER_TIMESTAMP)
        val headerNonce = request.header(HEADER_NONCE)
        val verifiedTs: Long
        if (!headerSig.isNullOrEmpty() || !headerTs.isNullOrEmpty() || !headerNonce.isNullOrEmpty()) {
            val tsLong = headerTs?.toLongOrNull()
                ?: return ImAdapterParseResult.Rejected(401, "FEISHU_INVALID_TIMESTAMP", "Malformed $HEADER_TIMESTAMP")
            if (abs(clockSeconds - tsLong) > maxSkewSeconds) {
                return ImAdapterParseResult.Rejected(401, "FEISHU_TIMESTAMP_EXPIRED", "Feishu timestamp out of window")
            }
            if (headerNonce.isNullOrEmpty() || headerSig.isNullOrEmpty()) {
                return ImAdapterParseResult.Rejected(401, "FEISHU_INCOMPLETE_SIGNATURE", "Missing nonce or signature")
            }
            val expectedSig = computeSignature(headerTs, headerNonce, expectedSecret, request.body)
            if (!ImSignatureCrypto.constantTimeEquals(expectedSig, headerSig.lowercase())) {
                return ImAdapterParseResult.Rejected(401, "FEISHU_INVALID_SIGNATURE", "Feishu signature mismatch")
            }
            verifiedTs = tsLong
        } else {
            val bodyToken = root.optJSONObject("header")?.optString("token")?.takeIf(String::isNotBlank)
                ?: root.optString("token").trim()
            if (bodyToken.isEmpty() || !ImSignatureCrypto.constantTimeEquals(expectedSecret, bodyToken)) {
                return ImAdapterParseResult.Rejected(401, "FEISHU_INVALID_TOKEN", "Feishu verification token mismatch")
            }
            verifiedTs = extractEventTimestampSeconds(root) ?: clockSeconds
        }

        val headerObj = root.optJSONObject("header")
        val event = root.optJSONObject("event") ?: return ImAdapterParseResult.Ignored("missing_event_body")
        val msgObj = event.optJSONObject("message") ?: return ImAdapterParseResult.Ignored("non_message_event")
        val senderObj = event.optJSONObject("sender")
        val senderIdObj = senderObj?.optJSONObject("sender_id")
        val senderId = listOf(
            senderIdObj?.optString("open_id"),
            senderIdObj?.optString("user_id"),
            senderIdObj?.optString("union_id"),
            senderObj?.optString("sender_id"),
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        val chatId = msgObj.optString("chat_id").trim().ifEmpty { senderId }
        val messageId = msgObj.optString("message_id").trim()
            .ifEmpty { headerObj?.optString("event_id")?.trim().orEmpty() }
        val text = extractFeishuText(msgObj.optString("content").trim())
        if (senderId.isEmpty() || text.isEmpty()) return ImAdapterParseResult.Ignored("empty_sender_or_text")
        val nonce = headerNonce?.takeIf(String::isNotBlank)
            ?: headerObj?.optString("event_id")?.takeIf(String::isNotBlank)
            ?: messageId.ifBlank { ImSignatureCrypto.sha256Hex("$verifiedTs.$senderId.$text").take(32) }
        return ImAdapterParseResult.Message(
            ImInboundMessage(ImGatewayChannel.FEISHU, senderId, chatId, messageId.ifBlank { nonce }, text, verifiedTs, nonce),
        )
    }

    override fun formatReply(chatId: String, replyToMessageId: String?, text: String, title: String?): ImOutboundPayload {
        val safeText = text.trim().take(MAX_REPLY_CHARS)
        val body = JSONObject().put("receive_id", chatId)
        if (!replyToMessageId.isNullOrBlank()) {
            body.put("reply_in_thread", false).put("reply_to_message_id", replyToMessageId)
        }
        if (!title.isNullOrBlank()) {
            val card = JSONObject()
                .put("header", JSONObject().put("title", JSONObject().put("tag", "plain_text").put("content", title.trim().take(80))))
                .put("elements", JSONArray().put(JSONObject().put("tag", "markdown").put("content", safeText)))
            body.put("msg_type", "interactive").put("content", card.toString())
        } else {
            body.put("msg_type", "text").put("content", JSONObject().put("text", safeText).toString())
        }
        return ImOutboundPayload(bodyJson = body.toString())
    }

    private fun extractEventTimestampSeconds(root: JSONObject): Long? {
        val raw = root.optJSONObject("event")?.optJSONObject("message")?.optString("create_time")?.toLongOrNull()
            ?: root.optJSONObject("header")?.optString("create_time")?.toLongOrNull() ?: return null
        return if (raw > 10_000_000_000L) raw / 1_000L else raw
    }

    private fun extractFeishuText(rawContent: String): String {
        val parsed = runCatching {
            if (rawContent.startsWith("{")) JSONObject(rawContent).optString("text") else rawContent
        }.getOrDefault(rawContent)
        return parsed.replace(MENTION_PLACEHOLDER, "").trim()
    }

    companion object {
        const val HEADER_SIGNATURE: String = "X-Lark-Signature"
        const val HEADER_TIMESTAMP: String = "X-Lark-Request-Timestamp"
        const val HEADER_NONCE: String = "X-Lark-Request-Nonce"
        private const val MAX_REPLY_CHARS = 3_500
        private val MENTION_PLACEHOLDER = Regex("""@_user_\d+\s*""")

        fun computeSignature(timestamp: String, nonce: String, secret: String, rawBody: String): String =
            ImSignatureCrypto.sha256Hex(timestamp + nonce + secret + rawBody)
    }
}

/**
 * Telegram Bot webhook adapter:
 * - Verifies `X-Telegram-Bot-Api-Secret-Token` in constant time.
 * - Extracts `from.id`, `chat.id`, `message_id`, `text`, and `date`, and formats `sendMessage` JSON.
 */
class TelegramImAdapter(
    private val maxSkewSeconds: Long = ImReplayNonceCache.DEFAULT_WINDOW_SECONDS,
) : ImChannelAdapter {
    override val channel: ImGatewayChannel = ImGatewayChannel.TELEGRAM

    override fun parseAndVerify(
        request: ImInboundHttpRequest,
        secret: String?,
        clockSeconds: Long,
    ): ImAdapterParseResult {
        val expectedSecret = secret?.trim().orEmpty()
        if (expectedSecret.isEmpty()) {
            return ImAdapterParseResult.Rejected(503, "IM_SECRET_NOT_CONFIGURED", "Telegram secret not configured")
        }
        val suppliedToken = request.header(HEADER_SECRET_TOKEN).orEmpty()
        if (suppliedToken.isEmpty() || !ImSignatureCrypto.constantTimeEquals(expectedSecret, suppliedToken)) {
            return ImAdapterParseResult.Rejected(401, "TELEGRAM_INVALID_SECRET_TOKEN", "Telegram secret token mismatch")
        }
        val root = runCatching { JSONObject(request.body) }.getOrNull()
            ?: return ImAdapterParseResult.Rejected(400, "TELEGRAM_INVALID_JSON", "Malformed Telegram update")
        val message = root.optJSONObject("message") ?: return ImAdapterParseResult.Ignored("no_message_in_update")
        val from = message.optJSONObject("from") ?: return ImAdapterParseResult.Ignored("missing_sender")
        if (from.optBoolean("is_bot", false)) return ImAdapterParseResult.Ignored("ignore_bot_sender")
        val chat = message.optJSONObject("chat") ?: return ImAdapterParseResult.Ignored("missing_chat")
        val text = message.optString("text").trim()
        if (text.isEmpty()) return ImAdapterParseResult.Ignored("empty_text")
        val senderId = from.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString()?.trim().orEmpty()
        val chatId = chat.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString()?.trim().orEmpty()
        if (senderId.isEmpty() || chatId.isEmpty()) return ImAdapterParseResult.Ignored("missing_ids")
        val messageDate = message.optLong("date", 0L)
        val effectiveTs = if (messageDate > 0L) messageDate else clockSeconds
        if (abs(clockSeconds - effectiveTs) > maxSkewSeconds) {
            return ImAdapterParseResult.Rejected(401, "TELEGRAM_TIMESTAMP_EXPIRED", "Telegram message timestamp expired")
        }
        val updateId = root.optLong("update_id", 0L)
        val messageId = message.opt("message_id")?.takeUnless { it == JSONObject.NULL }
            ?.toString()?.trim().orEmpty().ifBlank { "tg-$updateId" }
        return ImAdapterParseResult.Message(
            ImInboundMessage(ImGatewayChannel.TELEGRAM, senderId, chatId, messageId, text, effectiveTs, "tg:$updateId:$messageId"),
        )
    }

    override fun formatReply(chatId: String, replyToMessageId: String?, text: String, title: String?): ImOutboundPayload {
        val combined = (if (title.isNullOrBlank()) text.trim() else "${title.trim()}\n${text.trim()}").take(MAX_REPLY_CHARS)
        val body = JSONObject()
            .put("chat_id", chatId.toLongOrNull() ?: chatId)
            .put("text", combined)
            .put("disable_web_page_preview", true)
        replyToMessageId?.toLongOrNull()?.let { body.put("reply_to_message_id", it) }
        return ImOutboundPayload(bodyJson = body.toString())
    }

    companion object {
        const val HEADER_SECRET_TOKEN: String = "X-Telegram-Bot-Api-Secret-Token"
        private const val MAX_REPLY_CHARS = 4_000
    }
}

/**
 * Generic Signed Webhook adapter:
 * - Requires `X-Nexo-Timestamp` (±300s) and `X-Nexo-Signature` (`sha256=<hmac-sha256(secret, "$ts.$body")>`).
 */
class GenericWebhookImAdapter(
    private val maxSkewSeconds: Long = ImReplayNonceCache.DEFAULT_WINDOW_SECONDS,
) : ImChannelAdapter {
    override val channel: ImGatewayChannel = ImGatewayChannel.WEBHOOK

    override fun parseAndVerify(
        request: ImInboundHttpRequest,
        secret: String?,
        clockSeconds: Long,
    ): ImAdapterParseResult {
        val expectedSecret = secret?.trim().orEmpty()
        if (expectedSecret.isEmpty()) {
            return ImAdapterParseResult.Rejected(503, "IM_SECRET_NOT_CONFIGURED", "Webhook secret not configured")
        }
        val rawTimestamp = request.header(HEADER_TIMESTAMP).orEmpty()
        val rawSignature = request.header(HEADER_SIGNATURE).orEmpty()
        if (rawTimestamp.isEmpty() || rawSignature.isEmpty()) {
            return ImAdapterParseResult.Rejected(401, "WEBHOOK_MISSING_SIGNATURE", "Missing timestamp or signature")
        }
        val timestampSeconds = rawTimestamp.toLongOrNull()
            ?: return ImAdapterParseResult.Rejected(401, "WEBHOOK_INVALID_TIMESTAMP", "Malformed $HEADER_TIMESTAMP")
        if (abs(clockSeconds - timestampSeconds) > maxSkewSeconds) {
            return ImAdapterParseResult.Rejected(401, "WEBHOOK_TIMESTAMP_EXPIRED", "Webhook timestamp outside ±${maxSkewSeconds}s")
        }
        val normalizedSig = rawSignature.removePrefix(SIGNATURE_PREFIX).trim().lowercase()
        val expectedHex = ImSignatureCrypto.hmacSha256Hex(expectedSecret, "$rawTimestamp.${request.body}")
        if (normalizedSig.length != 64 || !ImSignatureCrypto.constantTimeEquals(expectedHex, normalizedSig)) {
            return ImAdapterParseResult.Rejected(401, "WEBHOOK_INVALID_SIGNATURE", "Webhook HMAC-SHA256 mismatch")
        }
        val root = runCatching { JSONObject(request.body) }.getOrNull()
            ?: return ImAdapterParseResult.Rejected(400, "WEBHOOK_INVALID_JSON", "Malformed webhook JSON body")
        val senderId = root.optString("sender_id").ifBlank { root.optString("senderId") }.trim()
        val chatId = root.optString("chat_id").ifBlank { root.optString("chatId") }.trim().ifEmpty { senderId }
        val text = root.optString("text").ifBlank { root.optString("command") }.trim()
        if (senderId.isEmpty() || text.isEmpty()) {
            return ImAdapterParseResult.Rejected(400, "WEBHOOK_MISSING_FIELDS", "sender_id and text are required")
        }
        val messageId = root.optString("message_id").ifBlank { root.optString("messageId") }.trim()
        val nonce = request.header(HEADER_NONCE)?.takeIf(String::isNotBlank)
            ?: messageId.takeIf(String::isNotBlank)?.let { "wh:$it" }
            ?: ImSignatureCrypto.sha256Hex("$rawTimestamp.$normalizedSig").take(32)
        return ImAdapterParseResult.Message(
            ImInboundMessage(ImGatewayChannel.WEBHOOK, senderId, chatId, messageId.ifBlank { nonce }, text, timestampSeconds, nonce),
        )
    }

    override fun formatReply(chatId: String, replyToMessageId: String?, text: String, title: String?): ImOutboundPayload {
        val body = JSONObject().put("chat_id", chatId).put("text", text.trim().take(MAX_REPLY_CHARS))
        if (!replyToMessageId.isNullOrBlank()) body.put("reply_to_message_id", replyToMessageId)
        if (!title.isNullOrBlank()) body.put("title", title.trim().take(80))
        return ImOutboundPayload(bodyJson = body.toString())
    }

    companion object {
        const val HEADER_SIGNATURE: String = "X-Nexo-Signature"
        const val HEADER_TIMESTAMP: String = "X-Nexo-Timestamp"
        const val HEADER_NONCE: String = "X-Nexo-Nonce"
        const val SIGNATURE_PREFIX: String = "sha256="
        private const val MAX_REPLY_CHARS = 4_000

        fun sign(secret: String, timestampSeconds: Long, body: String): String =
            SIGNATURE_PREFIX + ImSignatureCrypto.hmacSha256Hex(secret, "$timestampSeconds.$body")
    }
}
