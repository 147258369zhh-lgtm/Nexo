package io.github.mangi.nexo.fork.a2a

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process key/value store for the main UI process and the isolated `:a2a` service process.
 *
 * Android's `SharedPreferences` caches entries in-memory per process and `MODE_MULTI_PROCESS`
 * is deprecated and unreliable across concurrent processes. Every mutation here commits to
 * `SharedPreferences` (preserving backup/scanner compatibility and same-process listeners) and
 * atomically writes a typed JSON snapshot under `noBackupFilesDir/nexo_a2a_state/` under a
 * cross-process file lock. Readers always load fresh bytes directly from disk so token rotation,
 * revocation, and peer-policy edits take effect immediately inside a running `:a2a` process.
 */
class A2ACrossProcessPrefs(
    context: Context,
    private val name: String,
) {
    private val appContext: Context = context.applicationContext ?: context
    private val stateDir: File
        get() = File(appContext.noBackupFilesDir ?: appContext.filesDir, STATE_DIR_NAME)
    private val stateFile: File
        get() = File(stateDir, "$name.json")
    private val lockFile: File
        get() = File(stateDir, "$name.lock")

    @Suppress("DEPRECATION")
    fun freshPreferences(): SharedPreferences = appContext.getSharedPreferences(
        name,
        Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS,
    )

    fun readAll(): Map<String, Any> {
        val file = stateFile
        if (file.isFile && !isPrefsXmlExternallyNewer(file)) {
            readJsonSnapshot(file)?.let { return it }
        }
        return readFromPreferences()
    }

    fun getString(key: String, defaultValue: String? = null): String? =
        readAll()[key] as? String ?: defaultValue

    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean =
        readAll()[key] as? Boolean ?: defaultValue

    fun getInt(key: String, defaultValue: Int = 0): Int =
        (readAll()[key] as? Number)?.toInt() ?: defaultValue

    fun getLong(key: String, defaultValue: Long = 0L): Long =
        (readAll()[key] as? Number)?.toLong() ?: defaultValue

    @Suppress("UNCHECKED_CAST")
    fun getStringSet(key: String, defaultValue: Set<String>? = null): Set<String>? =
        (readAll()[key] as? Set<String>)?.toSet() ?: defaultValue

    fun contains(key: String): Boolean = key in readAll()

    fun mutate(block: MutableSnapshot.() -> Unit): Boolean {
        val dir = stateDir
        if (!dir.exists()) dir.mkdirs()
        val jvmLock = PROCESS_LOCKS.computeIfAbsent(lockFile.absolutePath) { Any() }
        return synchronized(jvmLock) {
            withCrossProcessFileLock(lockFile) {
                val base = LinkedHashMap<String, Any>(readAllLocked())
                val snapshot = MutableSnapshot(base)
                snapshot.block()
                if (!snapshot.changed) return@withCrossProcessFileLock true
                val prefsCommitted = commitToPreferences(snapshot.ops)
                if (!prefsCommitted) return@withCrossProcessFileLock false
                writeJsonSnapshotAtomically(stateFile, base)
            }
        }
    }

    private fun readAllLocked(): Map<String, Any> {
        val file = stateFile
        if (file.isFile && !isPrefsXmlExternallyNewer(file)) {
            readJsonSnapshot(file)?.let { return it }
        }
        return readFromPreferences()
    }

    private fun readFromPreferences(): Map<String, Any> {
        val raw = freshPreferences().all
        val result = LinkedHashMap<String, Any>(raw.size)
        for ((key, value) in raw) {
            when (value) {
                is Boolean, is Int, is Long, is String -> result[key] = value
                is Set<*> -> result[key] = value.filterIsInstance<String>().toSet()
            }
        }
        return result
    }

    private fun commitToPreferences(ops: List<MutationOp>): Boolean {
        val editor = freshPreferences().edit()
        for (op in ops) {
            when (op) {
                is MutationOp.PutBoolean -> editor.putBoolean(op.key, op.value)
                is MutationOp.PutInt -> editor.putInt(op.key, op.value)
                is MutationOp.PutLong -> editor.putLong(op.key, op.value)
                is MutationOp.PutString -> if (op.value == null) editor.remove(op.key) else editor.putString(op.key, op.value)
                is MutationOp.PutStringSet -> if (op.value == null) editor.remove(op.key) else editor.putStringSet(op.key, op.value.toSet())
                is MutationOp.Remove -> editor.remove(op.key)
            }
        }
        return editor.commit()
    }

    private fun isPrefsXmlExternallyNewer(snapshotFile: File): Boolean {
        val dataDir = runCatching { appContext.dataDir }.getOrNull() ?: return false
        val xml = File(File(dataDir, "shared_prefs"), "$name.xml")
        if (!xml.isFile) return false
        return xml.lastModified() > snapshotFile.lastModified() + EXTERNAL_XML_DRIFT_MS
    }

    class MutableSnapshot(private val values: MutableMap<String, Any>) {
        internal val ops = mutableListOf<MutationOp>()
        internal var changed: Boolean = false
            private set

        fun contains(key: String): Boolean = key in values
        fun getInt(key: String, defaultValue: Int = 0): Int = (values[key] as? Number)?.toInt() ?: defaultValue
        fun getString(key: String, defaultValue: String? = null): String? = values[key] as? String ?: defaultValue

        fun putBoolean(key: String, value: Boolean): MutableSnapshot = apply {
            values[key] = value
            ops += MutationOp.PutBoolean(key, value)
            changed = true
        }

        fun putInt(key: String, value: Int): MutableSnapshot = apply {
            values[key] = value
            ops += MutationOp.PutInt(key, value)
            changed = true
        }

        fun putLong(key: String, value: Long): MutableSnapshot = apply {
            values[key] = value
            ops += MutationOp.PutLong(key, value)
            changed = true
        }

        fun putString(key: String, value: String?): MutableSnapshot = apply {
            if (value == null) values.remove(key) else values[key] = value
            ops += MutationOp.PutString(key, value)
            changed = true
        }

        fun putStringSet(key: String, value: Set<String>?): MutableSnapshot = apply {
            if (value == null) values.remove(key) else values[key] = value.toSet()
            ops += MutationOp.PutStringSet(key, value?.toSet())
            changed = true
        }

        fun remove(key: String): MutableSnapshot = apply {
            values.remove(key)
            ops += MutationOp.Remove(key)
            changed = true
        }
    }

    internal sealed interface MutationOp {
        data class PutBoolean(val key: String, val value: Boolean) : MutationOp
        data class PutInt(val key: String, val value: Int) : MutationOp
        data class PutLong(val key: String, val value: Long) : MutationOp
        data class PutString(val key: String, val value: String?) : MutationOp
        data class PutStringSet(val key: String, val value: Set<String>?) : MutationOp
        data class Remove(val key: String) : MutationOp
    }

    private companion object {
        private const val STATE_DIR_NAME = "nexo_a2a_state"
        private const val EXTERNAL_XML_DRIFT_MS = 2_000L
        private val PROCESS_LOCKS = ConcurrentHashMap<String, Any>()

        private fun <T> withCrossProcessFileLock(lockFile: File, block: () -> T): T {
            val raf = runCatching { RandomAccessFile(lockFile, "rw") }.getOrNull()
                ?: return block()
            return raf.use { file ->
                val lock = runCatching { file.channel.lock() }.getOrNull()
                try {
                    block()
                } finally {
                    runCatching { lock?.release() }
                }
            }
        }

        private fun readJsonSnapshot(file: File): Map<String, Any>? = runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching emptyMap()
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, Any>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = root.optJSONObject(key) ?: continue
                when (entry.optString("t")) {
                    "b" -> result[key] = entry.getBoolean("v")
                    "i" -> result[key] = entry.getInt("v")
                    "l" -> result[key] = entry.getLong("v")
                    "s" -> result[key] = entry.getString("v")
                    "ss" -> {
                        val arr = entry.optJSONArray("v") ?: JSONArray()
                        val set = LinkedHashSet<String>(arr.length())
                        for (index in 0 until arr.length()) {
                            set += arr.getString(index)
                        }
                        result[key] = set
                    }
                }
            }
            result
        }.getOrNull()

        private fun writeJsonSnapshotAtomically(target: File, values: Map<String, Any>): Boolean = runCatching {
            val parent = target.parentFile ?: return@runCatching false
            if (!parent.exists()) parent.mkdirs()
            val root = JSONObject()
            for ((key, value) in values) {
                val entry = JSONObject()
                when (value) {
                    is Boolean -> {
                        entry.put("t", "b")
                        entry.put("v", value)
                    }
                    is Int -> {
                        entry.put("t", "i")
                        entry.put("v", value)
                    }
                    is Long -> {
                        entry.put("t", "l")
                        entry.put("v", value)
                    }
                    is String -> {
                        entry.put("t", "s")
                        entry.put("v", value)
                    }
                    is Set<*> -> {
                        entry.put("t", "ss")
                        val arr = JSONArray()
                        value.filterIsInstance<String>().forEach(arr::put)
                        entry.put("v", arr)
                    }
                    else -> continue
                }
                root.put(key, entry)
            }
            val tmp = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(root.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                true
            } catch (failure: Throwable) {
                runCatching { tmp.delete() }
                throw failure
            }
        }.getOrDefault(false)
    }
}

const val A2ABindAddress = "127.0.0.1"
const val A2ALanBindAddress = "0.0.0.0"

object A2ATransportMode {
    const val DIRECT = "direct"
    const val TAILSCALE = "tailscale"
    val values = setOf(DIRECT, TAILSCALE)
}

data class A2APeerTokenRecord(
    val tokenId: String,
    val label: String,
    val peerId: String,
    val createdAt: Long,
    val rotatedAt: Long,
)

data class A2AInboundSnapshot(
    val enabled: Boolean,
    val port: Int,
    val lanAddress: String?,
    val advertisedEndpointUrl: String?,
    val token: String,
    val lastError: String?,
    val transportMode: String = A2ATransportMode.DIRECT,
    val lastProbeHealthy: Boolean? = null,
    val lastProbeAt: Long? = null,
    val lastListenAddress: String? = null,
    val restartCount: Int = 0,
    val tailscaleAddress: String? = null,
    val tokenRotatedAt: Long = 0L,
    val tokenRotationIntervalDays: Int = A2AInboundConfigStore.DEFAULT_TOKEN_ROTATION_INTERVAL_DAYS,
    val tunnelKind: A2ATunnelKind = A2ATunnelKind.NONE,
    val peerTokens: List<A2APeerTokenRecord> = emptyList(),
) {
    val agentCardUrl: String?
        get() = endpointUrl?.let(A2AInboundConfigStore::agentCardUrlForEndpoint)

    val endpointUrl: String?
        get() {
            advertisedEndpointUrl?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)?.let { return it }
            val autoHost = when (transportMode) {
                A2ATransportMode.TAILSCALE -> tailscaleAddress?.takeIf(String::isNotBlank)
                else -> lanAddress?.takeIf(String::isNotBlank) ?: tailscaleAddress?.takeIf(String::isNotBlank)
            } ?: return null
            val formattedHost = if (autoHost.contains(':') && !autoHost.startsWith('[')) "[$autoHost]" else autoHost
            return "http://$formattedHost:$port/a2a".takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
        }

    val externalExposureActive: Boolean
        get() = endpointUrl != null

    val bindAddress: String
        get() = if (transportMode == A2ATransportMode.DIRECT && tunnelKind == A2ATunnelKind.NONE) {
            A2ALanBindAddress
        } else {
            A2ABindAddress
        }

    fun isTokenRotationDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (tokenRotatedAt <= 0L || tokenRotationIntervalDays <= 0) return false
        val intervalMs = tokenRotationIntervalDays.toLong() * 86_400_000L
        return nowMs - tokenRotatedAt >= intervalMs
    }
}

/** Local settings and encrypted token for Nexo's inbound A2A endpoint. */
class A2AInboundConfigStore(
    context: Context,
    private val secrets: A2ASecretStore = A2ASecretStore(context.applicationContext ?: context),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext ?: context
    private val store = A2ACrossProcessPrefs(appContext, PREFERENCES_NAME)

    fun observe(): Flow<A2AInboundSnapshot> = callbackFlow {
        val preferences = store.freshPreferences()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(Unit)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { snapshot() }.flowOn(Dispatchers.IO)

    fun isEnabled(): Boolean = store.getBoolean(KEY_ENABLED, false)

    fun snapshot(): A2AInboundSnapshot {
        val token = synchronized(TOKEN_LOCK) { loadToken() ?: rotateToken() }
        val values = store.readAll()
        val transportMode = (values[KEY_TRANSPORT_MODE] as? String)
            ?.takeIf { it in A2ATransportMode.values } ?: A2ATransportMode.DIRECT
        val port = (values[KEY_PORT] as? Number)?.toInt()
            ?.takeIf { it in MIN_PORT..MAX_PORT } ?: DEFAULT_PORT
        return A2AInboundSnapshot(
            enabled = values[KEY_ENABLED] as? Boolean ?: false,
            port = port,
            lanAddress = currentLanAddress(),
            advertisedEndpointUrl = (values[KEY_ADVERTISED_ENDPOINT_URL] as? String)
                ?.takeIf(::isValidAdvertisedEndpoint),
            transportMode = transportMode,
            token = token,
            tailscaleAddress = currentTailscaleAddress(),
            lastError = values[KEY_LAST_ERROR] as? String,
            lastProbeHealthy = values[KEY_LAST_PROBE_HEALTHY] as? Boolean,
            lastProbeAt = (values[KEY_LAST_PROBE_AT] as? Number)?.toLong()?.takeIf { it > 0L },
            lastListenAddress = values[KEY_LAST_LISTEN_ADDRESS] as? String,
            restartCount = (values[KEY_RESTART_COUNT] as? Number)?.toInt() ?: 0,
            tokenRotatedAt = ((values[KEY_TOKEN_ROTATED_AT] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L),
            tokenRotationIntervalDays = ((values[KEY_TOKEN_ROTATION_INTERVAL_DAYS] as? Number)?.toInt()
                ?: DEFAULT_TOKEN_ROTATION_INTERVAL_DAYS).coerceIn(MIN_TOKEN_ROTATION_DAYS, MAX_TOKEN_ROTATION_DAYS),
            tunnelKind = A2ATunnelKind.fromWireValue(values[KEY_TUNNEL_KIND] as? String)
                ?: if (transportMode == A2ATransportMode.TAILSCALE) {
                    A2ATunnelKind.SYSTEM_TAILSCALE
                } else {
                    A2ATunnelKind.NONE
                },
            peerTokens = parsePeerTokens(values[KEY_PEER_TOKENS_JSON] as? String),
        )
    }

    fun setEnabled(enabled: Boolean) {
        ensureToken()
        commit {
            putBoolean(KEY_ENABLED, enabled)
            putInt(KEY_PORT, DEFAULT_PORT)
            remove(KEY_LAST_ERROR)
        }
    }

    fun setLastError(message: String?) {
        commit {
            if (message.isNullOrBlank()) remove(KEY_LAST_ERROR) else putString(KEY_LAST_ERROR, message.take(500))
        }
    }

    fun setProbeState(healthy: Boolean, address: String?) {
        commit {
            putBoolean(KEY_LAST_PROBE_HEALTHY, healthy)
            putLong(KEY_LAST_PROBE_AT, System.currentTimeMillis())
            if (address.isNullOrBlank()) remove(KEY_LAST_LISTEN_ADDRESS)
            else putString(KEY_LAST_LISTEN_ADDRESS, address)
        }
    }

    fun recordRestart() {
        commit {
            putInt(KEY_RESTART_COUNT, getInt(KEY_RESTART_COUNT, 0) + 1)
        }
    }

    fun rotateToken(): String = synchronized(TOKEN_LOCK) {
        val token = generateRandomToken()
        secrets.save(TOKEN_ALIAS, token)
        commit {
            putLong(KEY_TOKEN_ROTATED_AT, clock())
            remove(KEY_LAST_ERROR)
        }
        token
    }

    fun listPeerTokens(): List<A2APeerTokenRecord> =
        parsePeerTokens(store.getString(KEY_PEER_TOKENS_JSON, null))

    fun createPeerToken(label: String): Pair<A2APeerTokenRecord, String> = synchronized(TOKEN_LOCK) {
        val cleanLabel = label.trim().take(MAX_PEER_LABEL_LENGTH)
        require(cleanLabel.isNotEmpty()) { "对端名称不能为空" }
        val existing = listPeerTokens()
        require(existing.size < MAX_PEER_TOKENS) { "最多支持 $MAX_PEER_TOKENS 个独立对端 Token" }
        val tokenId = "pt-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val secret = generateRandomToken()
        val now = clock()
        val record = A2APeerTokenRecord(
            tokenId = tokenId,
            label = cleanLabel,
            peerId = a2aTokenPeerId(secret),
            createdAt = now,
            rotatedAt = now,
        )
        secrets.save(peerTokenAlias(tokenId), secret)
        try {
            commit {
                putString(KEY_PEER_TOKENS_JSON, encodePeerTokens(existing + record))
                remove(KEY_LAST_ERROR)
            }
        } catch (failure: Throwable) {
            runCatching { secrets.delete(peerTokenAlias(tokenId)) }
            throw failure
        }
        record to secret
    }

    fun loadPeerTokenSecret(tokenId: String): String? = runCatching {
        secrets.load(peerTokenAlias(tokenId))
    }.getOrNull()?.takeIf(String::isNotBlank)

    fun loadPeerTokenSecrets(): List<String> = listPeerTokens().mapNotNull { record ->
        loadPeerTokenSecret(record.tokenId)
    }

    fun rotatePeerToken(tokenId: String): Pair<A2APeerTokenRecord, String> = synchronized(TOKEN_LOCK) {
        val existing = listPeerTokens()
        val current = existing.firstOrNull { it.tokenId == tokenId }
            ?: throw IllegalArgumentException("未找到对应的对端 Token")
        val secret = generateRandomToken()
        val updated = current.copy(
            peerId = a2aTokenPeerId(secret),
            rotatedAt = clock(),
        )
        secrets.save(peerTokenAlias(tokenId), secret)
        commit {
            putString(
                KEY_PEER_TOKENS_JSON,
                encodePeerTokens(existing.map { if (it.tokenId == tokenId) updated else it }),
            )
            remove(KEY_LAST_ERROR)
        }
        updated to secret
    }

    fun revokePeerToken(tokenId: String) = synchronized(TOKEN_LOCK) {
        val remaining = listPeerTokens().filterNot { it.tokenId == tokenId }
        commit {
            if (remaining.isEmpty()) remove(KEY_PEER_TOKENS_JSON)
            else putString(KEY_PEER_TOKENS_JSON, encodePeerTokens(remaining))
            remove(KEY_LAST_ERROR)
        }
        runCatching { secrets.delete(peerTokenAlias(tokenId)) }
    }

    fun setTokenRotationIntervalDays(days: Int) {
        require(days in MIN_TOKEN_ROTATION_DAYS..MAX_TOKEN_ROTATION_DAYS) {
            "Token rotation interval must be in $MIN_TOKEN_ROTATION_DAYS..$MAX_TOKEN_ROTATION_DAYS days"
        }
        commit { putInt(KEY_TOKEN_ROTATION_INTERVAL_DAYS, days) }
    }

    fun setTunnelKind(kind: A2ATunnelKind) {
        commit { putString(KEY_TUNNEL_KIND, kind.wireValue) }
    }

    fun loadToken(): String? = runCatching { secrets.load(TOKEN_ALIAS) }
        .getOrNull()
        ?.takeIf(String::isNotBlank)

    /** Set by a verified transport adapter, never by an unauthenticated network request. */
    fun setAdvertisedEndpoint(url: String?) {
        require(url == null || isValidAdvertisedEndpoint(url)) { "Invalid advertised A2A endpoint" }
        commit {
            if (url == null) remove(KEY_ADVERTISED_ENDPOINT_URL) else putString(KEY_ADVERTISED_ENDPOINT_URL, url)
        }
    }

    fun setTransportMode(mode: String) {
        require(mode in A2ATransportMode.values) { "Unsupported A2A transport mode" }
        commit {
            putString(KEY_TRANSPORT_MODE, mode)
            if (mode == A2ATransportMode.DIRECT) {
                putString(KEY_TUNNEL_KIND, A2ATunnelKind.NONE.wireValue)
            } else {
                val currentTunnel = A2ATunnelKind.fromWireValue(getString(KEY_TUNNEL_KIND, null))
                if (currentTunnel == null || currentTunnel == A2ATunnelKind.NONE) {
                    putString(KEY_TUNNEL_KIND, A2ATunnelKind.SYSTEM_TAILSCALE.wireValue)
                }
                val advertised = getString(KEY_ADVERTISED_ENDPOINT_URL, null)
                if (advertised != null && isNonTailscalePrivateEndpoint(advertised)) {
                    remove(KEY_ADVERTISED_ENDPOINT_URL)
                }
            }
        }
    }

    /** Commit atomically before a cross-process service read observes the setting. */
    private fun commit(edit: A2ACrossProcessPrefs.MutableSnapshot.() -> Unit) {
        check(store.mutate(edit)) { "A2A inbound settings were not saved" }
    }

    private fun ensureToken() {
        synchronized(TOKEN_LOCK) {
            if (loadToken() == null) rotateToken()
        }
    }

    companion object {
        private val TOKEN_LOCK = Any()
        const val DEFAULT_PORT = 43121
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val DEFAULT_TOKEN_ROTATION_INTERVAL_DAYS = 30
        const val MIN_TOKEN_ROTATION_DAYS = 1
        const val MAX_TOKEN_ROTATION_DAYS = 365
        private const val PREFERENCES_NAME = "nexo_a2a_inbound"
        private const val TOKEN_ALIAS = "a2a-inbound-v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_ADVERTISED_ENDPOINT_URL = "advertised_endpoint_url"
        private const val KEY_TRANSPORT_MODE = "transport_mode"
        private const val KEY_LAST_PROBE_HEALTHY = "last_probe_healthy"
        private const val KEY_LAST_PROBE_AT = "last_probe_at"
        private const val KEY_LAST_LISTEN_ADDRESS = "last_listen_address"
        private const val KEY_RESTART_COUNT = "restart_count"
        private const val KEY_TOKEN_ROTATED_AT = "token_rotated_at"
        private const val KEY_TOKEN_ROTATION_INTERVAL_DAYS = "token_rotation_interval_days"
        private const val KEY_TUNNEL_KIND = "tunnel_kind"
        private const val KEY_PEER_TOKENS_JSON = "peer_tokens_json"
        private const val MAX_PEER_TOKENS = 32
        private const val MAX_PEER_LABEL_LENGTH = 48

        private fun generateRandomToken(): String {
            val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        internal fun peerTokenAlias(tokenId: String): String = "a2a-peer-$tokenId"

        private fun parsePeerTokens(raw: String?): List<A2APeerTokenRecord> = runCatching {
            if (raw.isNullOrBlank()) return@runCatching emptyList()
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    val label = item.optString("label").trim()
                    val peerId = item.optString("peerId").trim()
                    if (id.isEmpty() || label.isEmpty() || peerId.isEmpty()) continue
                    add(
                        A2APeerTokenRecord(
                            tokenId = id,
                            label = label,
                            peerId = peerId,
                            createdAt = item.optLong("createdAt", 0L).coerceAtLeast(0L),
                            rotatedAt = item.optLong("rotatedAt", 0L).coerceAtLeast(0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())

        private fun encodePeerTokens(records: List<A2APeerTokenRecord>): String {
            val array = JSONArray()
            records.forEach { record ->
                array.put(
                    JSONObject()
                        .put("id", record.tokenId)
                        .put("label", record.label)
                        .put("peerId", record.peerId)
                        .put("createdAt", record.createdAt)
                        .put("rotatedAt", record.rotatedAt),
                )
            }
            return array.toString()
        }

        fun isValidAdvertisedEndpoint(value: String): Boolean = runCatching {
            val uri = java.net.URI(value)
            val host = uri.host?.takeIf(String::isNotBlank) ?: return@runCatching false
            val schemeAllowed = when (uri.scheme) {
                "https" -> true
                "http" -> isAllowedPrivateHttpHost(host)
                else -> false
            }
            schemeAllowed &&
                uri.userInfo == null &&
                uri.rawQuery == null &&
                uri.fragment == null &&
                uri.path == "/a2a"
        }.getOrDefault(false)

        internal fun agentCardUrlForEndpoint(endpointUrl: String): String? = runCatching {
            val uri = java.net.URI(endpointUrl)
            require(isValidAdvertisedEndpoint(endpointUrl))
            java.net.URI(
                uri.scheme,
                null,
                uri.host,
                uri.port,
                "/.well-known/agent-card.json",
                null,
                null,
            ).toString()
        }.getOrNull()

        fun currentLanAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces()
                ?.toList()
                .orEmpty()
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { iface ->
                    val name = iface.name.orEmpty().lowercase()
                    when {
                        name == "wlan0" -> 0
                        name.startsWith("wlan") || name.startsWith("wifi") -> 1
                        name.startsWith("eth") || name.startsWith("en") || name.startsWith("ap") -> 2
                        name.startsWith("tun") || name.startsWith("tailscale") || name.startsWith("rmnet") ||
                            name.startsWith("ccmni") || name.startsWith("dummy") -> 4
                        else -> 3
                    }
                }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { address -> !address.isLoopbackAddress && address.isA2ALanAddress() }
                ?.hostAddress
        }.getOrNull()

        fun currentTailscaleAddress(): String? {
            runCatching { NexoNetworkProxyProvider.currentTailnetIp() }
                .getOrNull()
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { return it }
            return runCatching {
                NetworkInterface.getNetworkInterfaces()
                    ?.toList()
                    .orEmpty()
                    .asSequence()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList().asSequence() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull(Inet4Address::isA2ATailnetAddress)
                    ?.hostAddress
            }.getOrNull()
        }

        private fun isNonTailscalePrivateEndpoint(value: String): Boolean = runCatching {
            val host = java.net.URI(value).host?.removeSurrounding("[", "]") ?: return@runCatching false
            if (isTailnetDomain(host)) return@runCatching false
            val address = java.net.InetAddress.getByName(host)
            address.isA2ALanAddress() && !address.isA2ATailnetAddress()
        }.getOrDefault(false)
    }
}

fun a2aTokenPeerId(token: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.UTF_8))
        .take(6)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return "token-$digest"
}
