package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import java.util.UUID
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class SavedConnectorConfig(
    val id: String,
    val name: String,
    val protocol: String,
    val endpoint: String = "",
    val socketPath: String = "",
    val enabled: Boolean = true,
    val credentialRevision: Long = 0,
    val configurationRevision: Long = 0,
    val vaultEntryId: String? = null,
) {
    fun validate() {
        require(id.length <= 256 && id.none(Char::isISOControl)) { "连接编号无效" }
        require(name.isNotBlank() && name.length <= 80) { "连接名称无效" }
        require(endpoint.length <= 4096 && socketPath.length <= 4096 && credentialRevision >= 0 && configurationRevision >= 0) { "连接配置超出范围" }
        require(vaultEntryId == null || (vaultEntryId.length <= 128 && vaultEntryId.none(Char::isISOControl))) { "凭证绑定编号无效" }
        require(protocol in SUPPORTED_PROTOCOLS) { "不支持的连接协议" }
        if (protocol in NETWORK_PROTOCOLS) require(endpoint.isNotBlank()) { "请填写连接地址" }
        if (protocol == "unix_socket") require(socketPath.isNotBlank()) { "请填写 Unix Socket 路径" }
    }

    companion object {
        val NETWORK_PROTOCOLS = setOf("rest", "websocket", "jsonrpc", "graphql", "sse")
        val SUPPORTED_PROTOCOLS = NETWORK_PROTOCOLS + setOf(
            "unix_socket", "intent", "broadcast", "mediastore", "sqlite", "shell", "stdio",
        )
    }
}

class ConnectorConfigStore(context: Context, private val secrets: AliasCredentialStore) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private data class Snapshot(
        val active: List<SavedConnectorConfig>,
        val unsupported: List<JSONObject>,
        val ids: Set<String>,
    )

    fun load(): List<SavedConnectorConfig> = synchronized(LOCK) { readSnapshot().active }

    private fun readSnapshot(): Snapshot {
        val raw = preferences.getString(KEY_CONNECTIONS, "[]") ?: error("连接配置无法读取，请先核对备份")
        require(raw.length <= 2 * 1024 * 1024) { "连接配置文件过大" }
        val array = try { JSONArray(raw) } catch (failure: Exception) { throw IllegalStateException("连接配置损坏，请先核对备份，原文件未覆盖", failure) }
        require(array.length() <= 256) { "连接配置数量超过限制" }
        val ids = mutableSetOf<String>()
        val unsupported = mutableListOf<JSONObject>()
        val active = buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val id = item.get("id") as? String
                require(!id.isNullOrBlank() && id.length <= 256 && id.none(Char::isISOControl)) { "连接编号损坏" }
                require(ids.add(id)) { "连接编号重复，原配置未覆盖" }
                val protocol = item.get("protocol") as? String
                require(!protocol.isNullOrBlank()) { "连接协议损坏" }
                if (protocol !in SavedConnectorConfig.SUPPORTED_PROTOCOLS) {
                    io.github.mangi.nexo.core.AndroidAgentLogger.warnThrottled("connector_skip_unsupported_protocol") {
                        "Skipped saved connector with unsupported protocol"
                    }
                    // Preserve retired and newer protocol payloads, including fields unknown to this version.
                    unsupported += item
                    continue
                }
                add(
                    SavedConnectorConfig(
                        id = id,
                        name = item.get("name") as String,
                        protocol = protocol,
                        endpoint = if (item.has("endpoint")) item.get("endpoint") as String else "",
                        socketPath = if (item.has("socketPath")) item.get("socketPath") as String else "",
                        enabled = if (item.has("enabled")) item.get("enabled") as Boolean else true,
                        credentialRevision = item.revision("credentialRevision"),
                        configurationRevision = item.revision("configurationRevision"),
                        vaultEntryId = if (item.isNull("vaultEntryId")) null else
                            (item.get("vaultEntryId") as String).trim().takeIf { it.isNotEmpty() && it != "null" },
                    ),
                )
            }
        }
        active.forEach { it.validate() }
        return Snapshot(active, unsupported, ids)
    }

    private fun JSONObject.revision(key: String): Long {
        if (!has(key)) return 0L
        val revision = get(key)
        require(revision is Long || revision is Int) { "连接修订号损坏" }
        return (revision as Number).toLong()
    }

    fun save(config: SavedConnectorConfig, bearerToken: String? = null): SavedConnectorConfig = synchronized(LOCK) {
        var normalized = config.copy(
            id = config.id.ifBlank { UUID.randomUUID().toString() },
            name = config.name.trim(),
            protocol = config.protocol.trim().lowercase(),
            endpoint = config.endpoint.trim(),
            socketPath = config.socketPath.trim(),
            vaultEntryId = config.vaultEntryId?.trim()?.takeIf(String::isNotBlank),
        )
        normalized.validate()
        val snapshot = readSnapshot()
        val values = snapshot.active.toMutableList()
        val index = values.indexOfFirst { it.id == normalized.id }
        val existing = values.getOrNull(index)
        require(existing != null || normalized.id !in snapshot.ids) { "连接编号已被保留" }
        require((existing?.configurationRevision ?: 0L) == normalized.configurationRevision) { "连接配置已变化，请重新打开" }
        val connectionChanged = existing != null && (existing.protocol != normalized.protocol || existing.endpoint != normalized.endpoint || existing.socketPath != normalized.socketPath)
        val vaultChanged = existing != null && existing.vaultEntryId != normalized.vaultEntryId
        val replaceSecret = !bearerToken.isNullOrEmpty() || connectionChanged || vaultChanged
        normalized = normalized.copy(credentialRevision = Math.addExact(existing?.credentialRevision ?: 0, if (replaceSecret) 1L else 0L),
            configurationRevision = Math.addExact(existing?.configurationRevision ?: 0, 1L))
        if (index >= 0) values[index] = normalized else values += normalized
        val encoded = encode(values, snapshot.unsupported)
        if (!bearerToken.isNullOrEmpty() || connectionChanged) {
            changeSecret(migratedAlias(normalized.id, snapshot), bearerToken, encoded)
        } else {
            persist(encoded)
        }
        return normalized
    }

    fun remove(id: String) = synchronized(LOCK) {
        val snapshot = readSnapshot()
        if (snapshot.active.none { it.id == id }) return@synchronized
        val encoded = encode(snapshot.active.filterNot { it.id == id }, snapshot.unsupported)
        changeSecret(migratedAlias(id, snapshot), null, encoded)
    }

    fun token(config: SavedConnectorConfig): String? = runCatching { tokenOrThrow(config) }.getOrNull()
    fun tokenOrThrow(config: SavedConnectorConfig): String? = synchronized(LOCK) {
        val snapshot = readSnapshot()
        val live = snapshot.active.singleOrNull { it.id == config.id } ?: error("连接配置已移除")
        check(live.credentialRevision == config.credentialRevision && live.endpoint == config.endpoint && live.protocol == config.protocol &&
            live.configurationRevision == config.configurationRevision) { "连接配置或凭据已变化" }
        secrets.load(migratedAlias(config.id, snapshot, requireUsable = true))
    }
    fun updateToken(id: String, value: String?, identityChanged: Boolean = true, expectedRevision: Long? = null) = synchronized(LOCK) {
        val snapshot = readSnapshot()
        val current = snapshot.active
        val config = requireNotNull(current.singleOrNull { it.id == id }) { "连接配置已移除" }
        require(expectedRevision == null || config.credentialRevision == expectedRevision) { "连接凭据已变化" }
        val encoded = if (!identityChanged) null else encode(current.map {
            if (it.id != id) it else config.copy(
                credentialRevision = Math.addExact(config.credentialRevision, 1L),
                configurationRevision = Math.addExact(config.configurationRevision, 1L),
            )
        }, snapshot.unsupported)
        changeSecret(migratedAlias(id, snapshot), value, encoded)
    }

    private fun changeSecret(alias: String, value: String?, encoded: String?) {
        val previous = secrets.encryptedSnapshot(alias)
        try {
            if (value.isNullOrEmpty()) secrets.deleteAliases(alias) else secrets.saveReplacing(alias, value, null)
            if (encoded != null) persist(encoded)
        } catch (failure: Exception) {
            runCatching { secrets.restoreEncryptedSnapshot(alias, previous) }
                .onFailure { if (it !== failure) failure.addSuppressed(it) }
            throw failure
        }
    }

    fun exportCredentials(): Map<String, String> = load().mapNotNull { config -> tokenOrThrow(config)?.let { config.id to it } }.toMap()

    private fun encode(values: List<SavedConnectorConfig>, unsupported: List<JSONObject>): String {
        require(values.size + unsupported.size <= 256) { "连接配置数量超过限制" }
        val array = JSONArray()
        values.forEach { config ->
            array.put(
                JSONObject()
                    .put("id", config.id)
                    .put("name", config.name)
                    .put("protocol", config.protocol)
                    .put("endpoint", config.endpoint)
                    .put("socketPath", config.socketPath)
                    .put("enabled", config.enabled)
                    .put("credentialRevision", config.credentialRevision)
                    .put("configurationRevision", config.configurationRevision)
                    .put("vaultEntryId", config.vaultEntryId ?: JSONObject.NULL),
            )
        }
        unsupported.forEach { array.put(it) }
        val encoded = array.toString()
        require(encoded.length <= 2 * 1024 * 1024) { "连接配置文件过大" }
        return encoded
    }

    private fun persist(encoded: String) {
        val previous = preferences.getString(KEY_CONNECTIONS, null)
        try {
            check(preferences.edit().putString(KEY_CONNECTIONS, encoded).commit()) { "连接配置保存失败" }
        } catch (failure: Exception) {
            // SharedPreferences publishes edits in memory even when the disk write fails.
            runCatching {
                check(preferences.edit().putString(KEY_CONNECTIONS, previous).commit()) { "连接配置恢复失败" }
            }.onFailure { if (it !== failure) failure.addSuppressed(it) }
            throw failure
        }
        mutableChanges.value++
    }

    private fun secretAlias(id: String): String = "c2-" + MessageDigest.getInstance("SHA-256")
        .digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }.take(60)

    private fun legacyAlias(id: String): String = "connector_${id.lowercase().replace(Regex("[^a-z0-9._-]"), "_")}".take(64)

    private fun migratedAlias(id: String, snapshot: Snapshot, requireUsable: Boolean = false): String {
        val current = secretAlias(id)
        if (secrets.encryptedSnapshot(current) != null) return current
        if (id !in snapshot.ids) return current
        val legacy = legacyAlias(id)
        val blocked = preferences.getStringSet("ambiguous_legacy_aliases", emptySet()).orEmpty()
        if (legacy in blocked || snapshot.ids.count { legacyAlias(it) == legacy } > 1) {
            if (legacy !in blocked) check(preferences.edit().putStringSet("ambiguous_legacy_aliases", blocked + legacy).commit()) { "连接凭据隔离失败" }
            // An ambiguous old credential is never assigned to either connection, even after one is deleted.
            check(!requireUsable || secrets.encryptedSnapshot(legacy) == null) { "旧连接凭据归属不明，请重新填写令牌" }
            return current
        }
        secrets.encryptedSnapshot(legacy)?.let { encrypted ->
            secrets.restoreEncryptedSnapshot(current, encrypted)
            secrets.deleteAliases(legacy)
        }
        return current
    }

    companion object {
        private val mutableChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val changes: kotlinx.coroutines.flow.StateFlow<Long> get() = mutableChanges
        private val LOCK = Any()
        private const val PREFERENCES_NAME = "nexo_connector_configs"
        private const val KEY_CONNECTIONS = "connections"
    }
}
