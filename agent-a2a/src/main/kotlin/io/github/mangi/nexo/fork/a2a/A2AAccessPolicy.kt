package io.github.mangi.nexo.fork.a2a

import android.content.Context
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable

object A2AToolTier {
    const val READ_ONLY = "read_only"
    const val RESTRICTED = "restricted"
    const val HIGH_RISK = "high_risk"
    const val CUSTOM = "custom"

    val configurable = setOf(READ_ONLY, RESTRICTED, CUSTOM)
}

@Serializable
data class A2AToolAccess(
    val peerId: String,
    val tier: String,
    val allowedTools: Set<String>,
) {
    companion object {
        val READ_ONLY_TOOLS = setOf(
            "device_status",
            "network_info",
            "get_current_context",
            "read_file",
            "list_directory",
            "stat_file",
            "recent_notifications",
            "recent_app_activity",
        )
        val RESTRICTED_TOOLS = READ_ONLY_TOOLS + setOf(
            "write_file",
            "edit_file",
            "terminal",
            "launch_app",
            "open_uri",
            "set_clipboard",
        )
        val HIGH_RISK_TOOLS = setOf(
            "automation_manage",
            "subagent",
            "terminal_daemon",
            "skills_install_from_github",
        )

        /** Named local tools only: no wildcards, remote supplied schemas, or privilege controls. */
        val CONFIGURABLE_TOOLS = (RESTRICTED_TOOLS + setOf(
            "glob_files", "grep_files", "read_image", "make_directory", "copy_file", "move_file",
            "inspect_app", "get_clipboard", "observe_screen", "wait", "wait_for_text", "wait_for_package",
            "web_search", "fetch_url", "browser_use", "tap", "tap_element", "long_press", "swipe", "scroll",
            "type_text", "press_key", "get_device_environment", "get_current_location",
            "search_notification_history", "app_usage_summary", "memory_get", "memory_search", "memory_write",
            "conversation_history", "skills_list", "skills_read", "skills_read_resource",
            "schedule_list", "schedule_create", "schedule_pause", "schedule_delete", "set_alarm", "set_timer",
            "voice_synthesize", "download_media", "cloud_document", "cloud_media", "connector_call",
            "goal_manage", "plan_manage", "notepad_manage", "project_workspace_status",
        )).filterTo(sortedSetOf()) {
            it !in HIGH_RISK_TOOLS &&
                io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier.classify(it) !=
                io.github.zhh_lgtm.nexo.kernel.api.EffectClass.HIGH_RISK
        }

        fun custom(peerId: String, tools: Set<String>): A2AToolAccess {
            require(tools.all { it in CONFIGURABLE_TOOLS }) { "Unsupported A2A tool grant" }
            return A2AToolAccess(peerId, A2AToolTier.CUSTOM, tools.toSortedSet())
        }

        fun readOnly(peerId: String): A2AToolAccess = A2AToolAccess(
            peerId = peerId,
            tier = A2AToolTier.READ_ONLY,
            allowedTools = READ_ONLY_TOOLS,
        )

        fun restricted(peerId: String): A2AToolAccess = A2AToolAccess(
            peerId = peerId,
            tier = A2AToolTier.RESTRICTED,
            allowedTools = (RESTRICTED_TOOLS - HIGH_RISK_TOOLS),
        )
    }
}

class A2AAccessPolicyStore(context: Context) {
    private val store = A2ACrossProcessPrefs(context.applicationContext ?: context, PREFERENCES_NAME)

    fun observePeers(): Flow<Map<String, String>> = callbackFlow {
        val preferences = store.freshPreferences()
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(Unit)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { peerTiers() }.flowOn(Dispatchers.IO)

    fun peerTiers(): Map<String, String> = peerTiersFrom(store.readAll())

    fun tier(peerId: String): String = peerTiers()[safePeerId(peerId)] ?: A2AToolTier.READ_ONLY

    fun customTools(peerId: String): Set<String> = customToolsFrom(store.readAll(), peerId)

    fun setCustomTools(peerId: String, tools: Set<String>) {
        A2AToolAccess.custom(peerId, tools)
        val safeId = safePeerId(peerId)
        check(
            store.mutate {
                putStringSet(CUSTOM_PREFIX + safeId, tools.toSet())
                putString(KEY_PREFIX + safeId, A2AToolTier.CUSTOM)
            },
        ) {
            "A2A authorization policy was not saved"
        }
    }

    fun setTier(peerId: String, tier: String) {
        require(tier in A2AToolTier.configurable) { "Unsupported A2A tool tier" }
        check(store.mutate { putString(KEY_PREFIX + safePeerId(peerId), tier) }) {
            "A2A authorization policy was not saved"
        }
    }

    fun observePeer(peerId: String) {
        val key = KEY_PREFIX + safePeerId(peerId)
        check(
            store.mutate {
                if (!contains(key)) putString(key, A2AToolTier.READ_ONLY)
            },
        ) {
            "A2A authorization policy was not initialized"
        }
    }

    fun editableTools(peerId: String): Set<String> =
        accessFor(peerId).allowedTools.intersect(A2AToolAccess.CONFIGURABLE_TOOLS)

    fun createPeerToken(store: A2AInboundConfigStore, label: String): Pair<A2APeerTokenRecord, String> =
        store.createPeerToken(label).also { (record, _) -> observePeer(record.peerId) }

    fun rotatePeerToken(store: A2AInboundConfigStore, tokenId: String): Pair<A2APeerTokenRecord, String> =
        store.rotatePeerToken(tokenId).also { (record, _) -> observePeer(record.peerId) }

    fun accessFor(peerId: String): A2AToolAccess {
        val values = store.readAll()
        val currentTier = peerTiersFrom(values)[safePeerId(peerId)] ?: A2AToolTier.READ_ONLY
        return if (currentTier == A2AToolTier.CUSTOM) {
            A2AToolAccess.custom(peerId, customToolsFrom(values, peerId))
        } else {
            accessForLegacyTier(peerId, currentTier)
        }
    }

    private fun peerTiersFrom(values: Map<String, Any>): Map<String, String> = values
        .filterKeys { it.startsWith(KEY_PREFIX) }
        .mapNotNull { (key, value) ->
            val peerId = key.removePrefix(KEY_PREFIX)
            val tier = value as? String
            peerId.takeIf(String::isNotBlank)?.let {
                it to (tier?.takeIf(A2AToolTier.configurable::contains) ?: A2AToolTier.READ_ONLY)
            }
        }.toMap()

    @Suppress("UNCHECKED_CAST")
    private fun customToolsFrom(values: Map<String, Any>, peerId: String): Set<String> {
        val safeId = safePeerId(peerId)
        val raw = (values[CUSTOM_PREFIX + safeId] as? Set<String>)
            ?: return accessForLegacyTier(peerId, peerTiersFrom(values)[safeId] ?: A2AToolTier.READ_ONLY)
                .allowedTools.intersect(A2AToolAccess.CONFIGURABLE_TOOLS)
        return raw.intersect(A2AToolAccess.CONFIGURABLE_TOOLS)
    }

    private fun accessForLegacyTier(peerId: String, tier: String): A2AToolAccess = when (tier) {
        A2AToolTier.RESTRICTED -> A2AToolAccess.restricted(peerId)
        else -> A2AToolAccess.readOnly(peerId)
    }

    companion object {
        private const val PREFERENCES_NAME = "nexo_a2a_access_policy"
        private const val KEY_PREFIX = "peer::"
        private const val CUSTOM_PREFIX = "tools::"

        fun tokenPeerId(token: String): String = a2aTokenPeerId(token)

        private fun safePeerId(peerId: String): String =
            peerId.trim().take(120).ifBlank { "unknown" }
    }
}

class A2ACredentialGrants internal constructor(
    val currentCredentialTiers: Map<String, String>,
    val inactiveAuthorizationCount: Int,
)

fun A2AInboundSnapshot.credentialGrants(peerTiers: Map<String, String>): A2ACredentialGrants {
    val inboundCredentialId = token.takeIf(String::isNotBlank)?.let(::a2aTokenPeerId)
    val currentCredentialTiers = inboundCredentialId?.let { id ->
        mapOf(id to (peerTiers[id] ?: A2AToolTier.READ_ONLY))
    }.orEmpty()
    val activeCredentialIds = buildSet {
        inboundCredentialId?.let(::add)
        peerTokens.forEach { add(it.peerId) }
    }
    val inactiveAuthorizationCount = peerTiers.keys.count { it !in activeCredentialIds }
    return A2ACredentialGrants(currentCredentialTiers, inactiveAuthorizationCount)
}

/** Strict decoding for the two local approval displays. Never used to authorize a peer. */
fun A2AInboundTaskEntity.approvalPeerId(): String? = accessJson?.let { raw ->
    runCatching { kotlinx.serialization.json.Json.decodeFromString<A2AToolAccess>(raw).peerId }.getOrNull()
}
