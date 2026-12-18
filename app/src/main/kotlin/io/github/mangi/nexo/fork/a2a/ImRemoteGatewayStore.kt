package io.github.mangi.nexo.fork.a2a

import android.content.Context
import android.content.SharedPreferences
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Cross-process config & Keystore-backed secret store for Remote IM Gateway.
 * Mirrors [A2AInboundConfigStore] so the UI process and isolated `:a2a` process stay synchronized
 * without referencing main-process repositories, DataStore, or Room databases.
 */
internal class ImRemoteGatewayStore(
    context: Context,
    private val secrets: A2ASecretStore = A2ASecretStore(context.applicationContext ?: context),
    private val replayCache: ImReplayNonceCache = ImReplayNonceCache(),
    private val clock: () -> Long = System::currentTimeMillis,
) : ImGatewayConfigProvider {
    private val appContext = context.applicationContext ?: context
    private val store = A2ACrossProcessPrefs(appContext, PREFERENCES_NAME)

    fun observe(): Flow<ImGatewayConfigSnapshot> = callbackFlow {
        val preferences = store.freshPreferences()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { snapshot() }.flowOn(Dispatchers.IO)

    override fun snapshot(): ImGatewayConfigSnapshot {
        val values = store.readAll()
        val activeChannel = ImGatewayChannel.fromWireValue(values[KEY_ACTIVE_CHANNEL] as? String)
            ?: ImGatewayChannel.WEBHOOK
        val enabledChannels = parseChannelCsv(values[KEY_ENABLED_CHANNELS] as? String)
            .mapNotNull(ImGatewayChannel::fromWireValue).toSet()
        val sendersByChannel = LinkedHashMap<ImGatewayChannel, Set<String>>()
        val chatsByChannel = LinkedHashMap<ImGatewayChannel, Set<String>>()
        val secretChannels = LinkedHashSet<ImGatewayChannel>()
        for (channel in ImGatewayChannel.entries) {
            @Suppress("UNCHECKED_CAST")
            val senders = (values[sendersKey(channel)] as? Set<String>).orEmpty()
                .map(String::trim).filter(String::isNotEmpty).toSet()
            if (senders.isNotEmpty()) sendersByChannel[channel] = senders
            @Suppress("UNCHECKED_CAST")
            val chats = (values[chatsKey(channel)] as? Set<String>).orEmpty()
                .map(String::trim).filter(String::isNotEmpty).toSet()
            if (chats.isNotEmpty()) chatsByChannel[channel] = chats
            if (!secrets.encryptedSnapshot(channel.secretAlias).isNullOrBlank()) secretChannels += channel
        }
        return ImGatewayConfigSnapshot(
            enabled = values[KEY_ENABLED] as? Boolean ?: false,
            activeChannel = activeChannel,
            enabledChannels = enabledChannels,
            allowedSendersByChannel = sendersByChannel,
            allowedChatsByChannel = chatsByChannel,
            outboundWebhookUrl = (values[KEY_OUTBOUND_WEBHOOK_URL] as? String)?.takeIf(::isValidOutboundWebhookUrl),
            artifactRelayEnabled = values[KEY_ARTIFACT_RELAY_ENABLED] as? Boolean ?: false,
            configuredSecretChannels = secretChannels,
        )
    }

    fun setEnabled(enabled: Boolean) = commit {
        putBoolean(KEY_ENABLED, enabled)
        if (enabled && parseChannelCsv(getString(KEY_ENABLED_CHANNELS)).isEmpty()) {
            val active = ImGatewayChannel.fromWireValue(getString(KEY_ACTIVE_CHANNEL)) ?: ImGatewayChannel.WEBHOOK
            putString(KEY_ENABLED_CHANNELS, active.wireValue)
        }
    }

    fun setActiveChannel(channel: ImGatewayChannel) = commit { putString(KEY_ACTIVE_CHANNEL, channel.wireValue) }

    fun setChannelEnabled(channel: ImGatewayChannel, enabled: Boolean) = commit {
        val current = parseChannelCsv(getString(KEY_ENABLED_CHANNELS)).toMutableSet()
        if (enabled) current += channel.wireValue else current -= channel.wireValue
        putString(KEY_ENABLED_CHANNELS, current.sorted().joinToString(","))
    }

    fun setAllowedSenders(channel: ImGatewayChannel, senderIds: Set<String>) =
        commit { putStringSet(sendersKey(channel), sanitizeIds(senderIds)) }

    fun addAllowedSender(channel: ImGatewayChannel, senderId: String) {
        val clean = sanitizeSingleId(senderId) ?: return
        setAllowedSenders(channel, snapshot().allowedSenders(channel) + clean)
    }

    fun removeAllowedSender(channel: ImGatewayChannel, senderId: String) {
        setAllowedSenders(channel, snapshot().allowedSenders(channel) - senderId.trim())
    }

    fun setAllowedChats(channel: ImGatewayChannel, chatIds: Set<String>) =
        commit { putStringSet(chatsKey(channel), sanitizeIds(chatIds)) }

    fun setOutboundWebhookUrl(url: String?) {
        val trimmed = url?.trim().takeIf { !it.isNullOrEmpty() }
        require(trimmed == null || isValidOutboundWebhookUrl(trimmed)) { "Outbound webhook URL must be valid HTTPS" }
        commit {
            if (trimmed == null) remove(KEY_OUTBOUND_WEBHOOK_URL) else putString(KEY_OUTBOUND_WEBHOOK_URL, trimmed)
        }
    }

    fun setArtifactRelayEnabled(enabled: Boolean) = commit { putBoolean(KEY_ARTIFACT_RELAY_ENABLED, enabled) }

    fun setVerificationSecret(channel: ImGatewayChannel, secret: String?) {
        val trimmed = secret?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            secrets.delete(channel.secretAlias)
        } else {
            require(trimmed.length in MIN_SECRET_LENGTH..MAX_SECRET_LENGTH) {
                "Verification secret length must be in $MIN_SECRET_LENGTH..$MAX_SECRET_LENGTH"
            }
            secrets.save(channel.secretAlias, trimmed)
        }
        commit { putLong(KEY_SECRETS_UPDATED_AT, clock()) }
    }

    fun rotateVerificationSecret(channel: ImGatewayChannel): String {
        val generated = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        setVerificationSecret(channel, generated)
        return generated
    }

    override fun loadVerificationSecret(channel: ImGatewayChannel): String? =
        runCatching { secrets.load(channel.secretAlias) }.getOrNull()?.takeIf(String::isNotBlank)

    override fun checkAndRecordReplay(channel: ImGatewayChannel, timestampSeconds: Long, nonce: String) =
        replayCache.checkAndRecord(channel, timestampSeconds, nonce)

    private fun commit(edit: A2ACrossProcessPrefs.MutableSnapshot.() -> Unit) {
        check(store.mutate(edit)) { "IM gateway settings were not saved" }
    }

    companion object {
        internal const val PREFERENCES_NAME: String = "nexo_im_remote_gateway"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_ACTIVE_CHANNEL = "active_channel"
        private const val KEY_ENABLED_CHANNELS = "enabled_channels"
        private const val KEY_OUTBOUND_WEBHOOK_URL = "outbound_webhook_url"
        private const val KEY_ARTIFACT_RELAY_ENABLED = "artifact_relay_enabled"
        private const val KEY_SECRETS_UPDATED_AT = "secrets_updated_at"
        private const val MIN_SECRET_LENGTH = 8
        private const val MAX_SECRET_LENGTH = 256
        private const val MAX_ALLOWLIST_ENTRIES = 64

        private fun sendersKey(channel: ImGatewayChannel): String = "senders_${channel.wireValue}"
        private fun chatsKey(channel: ImGatewayChannel): String = "chats_${channel.wireValue}"

        private fun parseChannelCsv(raw: String?): Set<String> =
            raw.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toCollection(LinkedHashSet())

        private fun sanitizeSingleId(raw: String): String? =
            raw.trim().take(128).takeIf { it.isNotEmpty() && !it.any(Char::isISOControl) }

        private fun sanitizeIds(raw: Set<String>): Set<String> =
            raw.asSequence().mapNotNull(::sanitizeSingleId).take(MAX_ALLOWLIST_ENTRIES).toCollection(LinkedHashSet())

        internal fun isValidOutboundWebhookUrl(url: String): Boolean = runCatching {
            val uri = URI(url)
            val host = uri.host?.trim().orEmpty()
            val schemeOk = uri.scheme == "https" ||
                (uri.scheme == "http" && (host == "127.0.0.1" || host.equals("localhost", ignoreCase = true)))
            schemeOk && host.isNotEmpty() && uri.userInfo == null && uri.fragment == null
        }.getOrDefault(false)
    }
}
