package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkEnvelope

import io.github.mangi.nexo.data.db.CredentialVaultDao
import io.github.mangi.nexo.data.db.CredentialVaultEntity
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.crypto.SecretKey
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The host owns the Room instance. Encrypted payloads are bound to the id and host. */
class CredentialVaultRepository(
    private val dao: () -> CredentialVaultDao,
    keyProvider: ((create: Boolean) -> SecretKey)? = null,
) {
    private val cipher = if (keyProvider == null) CredentialVaultCipher() else CredentialVaultCipher(keyProvider)

    fun listAll(): List<CredentialVaultEntry> = dao().listAll().map(::toModel)

    fun listByKind(kind: String): List<CredentialVaultEntry> = dao().listByKind(kind).map(::toModel)

    fun findByHost(hostOrUrl: String): List<CredentialVaultEntry> {
        val normalized = normalizeHost(hostOrUrl)
        if (normalized.isEmpty()) return emptyList()
        return dao().listAll()
            .filter { hostMatches(it.host, normalized) }
            .sortedWith(
                compareByDescending<CredentialVaultEntity> { it.host == normalized }
                    .thenByDescending { it.updatedAt },
            )
            .map(::toModel)
    }

    fun findById(id: String): CredentialVaultEntry? {
        val clean = id.trim()
        if (clean.isEmpty()) return null
        return dao().findById(clean)?.let(::toModel)
    }

    fun count(): Int = dao().count()

    fun upsert(draft: CredentialVaultDraft): CredentialVaultEntry {
        val kind = draft.kind.trim().uppercase(Locale.ROOT)
        require(kind in CredentialVaultKind.values) { "不支持的凭证类型：$kind" }
        val normalizedHost = normalizeHost(draft.hostOrUrl.ifBlank { draft.originUrl })
        require(normalizedHost.isNotEmpty() && normalizedHost.length <= 253) { "请填写有效域名或网址" }
        val label = draft.label.trim().ifBlank { normalizedHost }.take(80)
        require(label.none(Char::isISOControl)) { "凭证名称包含无效字符" }
        if (kind == CredentialVaultKind.WEB_SESSION && draft.originUrl.isNotBlank()) {
            require(hostMatches(normalizedHost, draft.originUrl)) { "登录来源与凭证域名不匹配" }
        }
        val originUrl = sanitizeOriginUrl(draft.originUrl, normalizedHost)
        val username = draft.username.trim().take(256)
        val notes = draft.notes.trim().take(1_000)
        require(draft.payload.hasAnySecret()) { "凭证内容不能为空" }

        val existing = draft.id.trim().takeIf(String::isNotBlank)?.let { dao().findById(it) }
        require(existing == null || normalizeHost(existing.host) == normalizedHost) { "不能更换已绑定凭证的域名" }
        val id = existing?.id ?: draft.id.trim().takeIf { VAULT_ID.matches(it) }
            ?: ("vault-" + UUID.randomUUID().toString().lowercase(Locale.ROOT))
        val now = System.currentTimeMillis()
        val sanitizedPayload = sanitizePayload(draft.payload)
        require(sanitizedPayload.hasAnySecret()) { "凭证内容无效" }
        val cookieCount = if (draft.cookieCount > 0) draft.cookieCount else countCookies(sanitizedPayload.cookies)
        val encodedJson = encodePayload(sanitizedPayload)
        val encrypted = cipher.encrypt(id, normalizedHost, encodedJson)

        val entity = CredentialVaultEntity(
            id = id,
            label = label,
            kind = kind,
            host = normalizedHost,
            originUrl = originUrl,
            username = username,
            encryptedPayload = encrypted,
            cookieCount = cookieCount.coerceAtLeast(0),
            notes = notes,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
            lastUsedAt = existing?.lastUsedAt ?: 0L,
        )
        return toModel(dao().saveIfUnchanged(entity, existing?.encryptedPayload))
    }

    fun saveWebSession(
        entryId: String,
        label: String,
        host: String,
        originUrl: String,
        cookies: String,
        storageTokens: Map<String, String>,
    ): CredentialVaultEntry {
        val cookieCount = countCookies(cookies)
        val explicitAuth = storageTokens.entries
            .firstOrNull { it.key.equals("authorization", ignoreCase = true) }
            ?.value
            .orEmpty()
        return upsert(
            CredentialVaultDraft(
                id = entryId,
                label = label,
                kind = CredentialVaultKind.WEB_SESSION,
                hostOrUrl = host,
                originUrl = originUrl,
                payload = CredentialVaultPayload(
                    cookies = cookies,
                    authorization = explicitAuth,
                    storageTokens = storageTokens,
                ),
                cookieCount = cookieCount,
                notes = "网页会话捕获（Cookie $cookieCount 项，令牌 ${storageTokens.size} 项）",
            ),
        )
    }

    fun delete(id: String): Boolean {
        val clean = id.trim()
        if (clean.isEmpty()) return false
        return dao().deleteById(clean) > 0
    }

    fun readPayload(id: String): CredentialVaultPayload? {
        val entity = dao().findById(id.trim()) ?: return null
        return readAndUpgrade(entity)
    }

    fun inspectMetadata(id: String): CredentialVaultInspection? {
        val entity = dao().findById(id.trim()) ?: return null
        val payload = try {
            readAndUpgrade(entity)
        } catch (_: CredentialVaultUnavailable) {
            null
        }
        return CredentialVaultInspection(
            entry = toModel(entity),
            hasCookies = !payload?.cookies.isNullOrBlank(),
            hasAuthorization = !payload?.authorization.isNullOrBlank(),
            hasBearerToken = !payload?.bearerToken.isNullOrBlank(),
            hasPassword = !payload?.password.isNullOrBlank(),
            headerNames = payload?.headers?.keys?.sorted().orEmpty(),
            storageTokenKeys = payload?.storageTokens?.keys?.sorted().orEmpty(),
            secretReadable = payload != null,
        )
    }

    private fun readAndUpgrade(entity: CredentialVaultEntity): CredentialVaultPayload {
        val clear = cipher.decrypt(entity.id, entity.host, entity.encryptedPayload)
        val value = decodePayload(clear)
        upgrade(entity, clear)
        return value
    }

    private fun upgrade(entity: CredentialVaultEntity, clear: String) {
        if (!entity.encryptedPayload.startsWith(CredentialVaultCipher.LEGACY_PREFIX)) return
        TinkEnvelope.migrateIfPossible {
            val replacement = cipher.encrypt(entity.id, entity.host, clear)
            dao().migratePayload(entity.id, entity.encryptedPayload, replacement)
        }
    }

    fun revision(id: String): String? {
        val row = dao().findById(id.trim()) ?: return null
        if (!row.encryptedPayload.startsWith(CredentialVaultCipher.LEGACY_PREFIX)) return revision(row)
        // Issue a new approval against the rewrapped row, never a stale ciphertext fingerprint.
        TinkEnvelope.migrateIfPossible { readAndUpgrade(row) }
        return dao().findById(row.id)?.let { revision(it) }
    }

    private fun revision(entity: CredentialVaultEntity): String {
        val material = "${entity.id}\u0000${entity.host}\u0000${entity.updatedAt}\u0000${entity.encryptedPayload}"
        return "vault:" + MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun matchesUrl(id: String, url: String): Boolean {
        val targetHost = normalizeHost(url)
        if (targetHost.isEmpty()) return false
        val entity = dao().findById(id.trim()) ?: return false
        return hostMatches(entity.host, targetHost)
    }

    /**
     * Resolves `Cookie` / `Authorization` / custom headers ONLY when the entry's bound host
     * matches [url]'s host or parent domain, preventing cross-domain credential leakage.
     */
    fun resolveRequestHeadersForUrl(
        url: String,
        entryId: String? = null,
        expectedRevision: String? = null,
    ): Map<String, String> {
        val targetHost = normalizeHost(url)
        if (targetHost.isEmpty()) return emptyMap()
        val matched = if (!entryId.isNullOrBlank()) {
            dao().findById(entryId.trim())?.takeIf { hostMatches(it.host, targetHost) }
        } else {
            dao().listAll()
                .filter { hostMatches(it.host, targetHost) }
                .sortedWith(
                    compareByDescending<CredentialVaultEntity> { it.host == targetHost }
                        .thenByDescending { it.kind == CredentialVaultKind.WEB_SESSION }
                        .thenByDescending { it.updatedAt },
                )
                .firstOrNull()
        } ?: return emptyMap()

        // Compare the very same row we decrypt. markUsedIfCurrent also catches changes during decryption.
        if (expectedRevision != null && expectedRevision != revision(matched)) return emptyMap()
        val clear = cipher.decrypt(matched.id, matched.host, matched.encryptedPayload)
        val payload = decodePayload(clear)
        val headers = linkedMapOf<String, String>()
        payload.headers.forEach { (name, value) ->
            if (isSafeHeaderName(name) && isSafeHeaderValue(value) &&
                name.uppercase(Locale.ROOT) !in FORBIDDEN_TRANSPORT_HEADERS
            ) {
                headers[name] = value
            }
        }
        if (payload.cookies.isNotBlank() && isSafeHeaderValue(payload.cookies)) {
            headers["Cookie"] = payload.cookies
        }
        val authValue = when {
            payload.authorization.isNotBlank() -> payload.authorization
            payload.bearerToken.isNotBlank() -> "Bearer ${payload.bearerToken}"
            else -> resolveStorageAuthorization(payload.storageTokens)
        }
        if (!authValue.isNullOrBlank() && isSafeHeaderValue(authValue)) {
            headers["Authorization"] = authValue
        }
        if (headers.isNotEmpty()) {
            val updated = dao().markUsedIfCurrent(
                matched.id, matched.host, matched.encryptedPayload, System.currentTimeMillis(),
            )
            if (updated != 1) return emptyMap()
        }
        upgrade(matched, clear)
        return headers
    }

    private fun resolveStorageAuthorization(storageTokens: Map<String, String>): String? {
        if (storageTokens.isEmpty()) return null
        val explicitAuth = storageTokens.entries.firstOrNull { (k, v) ->
            k.equals("authorization", ignoreCase = true) && v.isNotBlank()
        }?.value
        if (!explicitAuth.isNullOrBlank()) {
            return if (explicitAuth.startsWith("Bearer ", ignoreCase = true) ||
                explicitAuth.startsWith("Basic ", ignoreCase = true) ||
                explicitAuth.startsWith("Token ", ignoreCase = true)
            ) explicitAuth else "Bearer $explicitAuth"
        }
        val tokenValue = storageTokens.entries.firstOrNull { (k, v) ->
            val lower = k.lowercase(Locale.ROOT)
            (lower == "access_token" || lower == "accesstoken" || lower == "auth_token" ||
                lower == "authtoken" || lower == "jwt" || lower == "token") && v.isNotBlank()
        }?.value ?: return null
        return if (tokenValue.startsWith("Bearer ", ignoreCase = true)) tokenValue else "Bearer $tokenValue"
    }

    private fun sanitizePayload(raw: CredentialVaultPayload): CredentialVaultPayload {
        val cleanHeaders = linkedMapOf<String, String>()
        raw.headers.forEach { (k, v) ->
            val key = k.trim()
            val value = v.trim()
            if (key.isNotEmpty() && value.isNotEmpty() && isSafeHeaderName(key) &&
                isSafeHeaderValue(value) && key.uppercase(Locale.ROOT) !in FORBIDDEN_TRANSPORT_HEADERS &&
                cleanHeaders.size < MAX_CUSTOM_HEADERS
            ) {
                cleanHeaders[key] = value
            }
        }
        val cleanStorage = linkedMapOf<String, String>()
        raw.storageTokens.forEach { (k, v) ->
            val key = k.trim().take(128)
            val value = v.trim().take(8_192)
            if (key.isNotEmpty() && value.isNotEmpty() && isSafeHeaderValue(value) &&
                cleanStorage.size < MAX_STORAGE_KEYS
            ) {
                cleanStorage[key] = value
            }
        }
        return CredentialVaultPayload(
            cookies = raw.cookies.trim().take(MAX_COOKIE_LENGTH).takeIf(::isSafeHeaderValue).orEmpty(),
            authorization = raw.authorization.trim().take(8_192).takeIf(::isSafeHeaderValue).orEmpty(),
            password = raw.password.take(4_096),
            bearerToken = raw.bearerToken.trim().take(8_192).takeIf(::isSafeHeaderValue).orEmpty(),
            headers = cleanHeaders,
            storageTokens = cleanStorage,
        )
    }

    private fun encodePayload(payload: CredentialVaultPayload): String = JSONObject()
        .put("cookies", payload.cookies)
        .put("authorization", payload.authorization)
        .put("password", payload.password)
        .put("bearerToken", payload.bearerToken)
        .put("headers", JSONObject(payload.headers))
        .put("storageTokens", JSONObject(payload.storageTokens))
        .toString()

    private fun decodePayload(raw: String): CredentialVaultPayload {
        val json = runCatching { JSONObject(raw) }.getOrElse { throw CredentialVaultUnavailable() }
        val headersObj = json.optJSONObject("headers")
        val headers = linkedMapOf<String, String>()
        headersObj?.keys()?.forEach { key ->
            headersObj.optString(key).takeIf(String::isNotBlank)?.let { headers[key] = it }
        }
        val storageObj = json.optJSONObject("storageTokens")
        val storage = linkedMapOf<String, String>()
        storageObj?.keys()?.forEach { key ->
            storageObj.optString(key).takeIf(String::isNotBlank)?.let { storage[key] = it }
        }
        return CredentialVaultPayload(
            cookies = json.optString("cookies"),
            authorization = json.optString("authorization"),
            password = json.optString("password"),
            bearerToken = json.optString("bearerToken"),
            headers = headers,
            storageTokens = storage,
        )
    }

    private fun sanitizeOriginUrl(raw: String, normalizedHost: String): String {
        val fallback = if (':' in normalizedHost) "https://[$normalizedHost]" else "https://$normalizedHost"
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048 || !hostMatches(normalizedHost, trimmed)) return fallback
        val url = trimmed.toHttpUrlOrNull() ?: return fallback
        // Browser callbacks often carry login codes and tokens. Keep only the re-login path.
        return url.newBuilder().username("").password("").query(null).fragment(null).build().toString()
    }

    private fun toModel(entity: CredentialVaultEntity): CredentialVaultEntry = CredentialVaultEntry(
        id = entity.id,
        label = entity.label,
        kind = entity.kind,
        host = entity.host,
        originUrl = sanitizeOriginUrl(entity.originUrl, entity.host),
        username = entity.username,
        cookieCount = entity.cookieCount,
        notes = entity.notes,
        createdAt = entity.createdAt,
        updatedAt = entity.updatedAt,
        lastUsedAt = entity.lastUsedAt,
    )

    companion object {
        private val VAULT_ID = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
        private val SAFE_HEADER_NAME = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}")
        private val FORBIDDEN_TRANSPORT_HEADERS = setOf(
            "HOST",
            "CONTENT-LENGTH",
            "TRANSFER-ENCODING",
            "CONNECTION",
            "PROXY-AUTHORIZATION",
        )
        private const val MAX_CUSTOM_HEADERS = 32
        private const val MAX_STORAGE_KEYS = 32
        private const val MAX_COOKIE_LENGTH = 32_768

        fun normalizeHost(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any(Char::isISOControl) || '\\' in trimmed) return ""
            val candidate = when {
                "://" in trimmed -> trimmed
                trimmed.count { it == ':' } > 1 && trimmed.all { it.isDigit() || it in "aAbBcCdDeEfF:." } ->
                    "https://[$trimmed]"
                else -> "https://$trimmed"
            }
            val uri = try { URI(candidate) } catch (_: java.net.URISyntaxException) { return "" }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme !in setOf("https", "http", "wss", "ws") ||
                uri.rawAuthority.isNullOrEmpty() || uri.rawUserInfo != null || '%' in uri.rawAuthority
            ) return ""
            val host = ("https://" + uri.rawAuthority).toHttpUrlOrNull()?.host ?: return ""
            return host.removeSuffix(".").takeUnless { it.endsWith('.') || ".." in it }.orEmpty()
        }

        fun hostMatches(boundHost: String, targetHost: String): Boolean {
            val bound = normalizeHost(boundHost)
            val target = normalizeHost(targetHost)
            if (bound.isEmpty() || target.isEmpty()) return false
            if (target == bound) return true
            if (isIpLiteral(bound) || isIpLiteral(target)) return false
            if ('.' !in bound) return false
            if (!target.endsWith(".$bound")) return false
            // Never treat a public suffix as the owner of unrelated tenants.
            return ("https://" + bound).toHttpUrlOrNull()?.topPrivateDomain() != null
        }

        fun countCookies(cookieHeader: String): Int =
            cookieHeader.split(';')
                .map(String::trim)
                .count { it.contains('=') && it.substringBefore('=').isNotBlank() }

        fun mergeCookieStrings(vararg cookieStrings: String?): String {
            val merged = linkedMapOf<String, String>()
            cookieStrings.forEach { raw ->
                if (raw.isNullOrBlank()) return@forEach
                raw.split(';').forEach { part ->
                    val trimmed = part.trim()
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        val name = trimmed.substring(0, eq).trim()
                        val value = trimmed.substring(eq + 1).trim()
                        if (name.isNotEmpty() && isSafeHeaderValue(name) && isSafeHeaderValue(value)) {
                            merged[name] = value
                        }
                    }
                }
            }
            return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        private fun isIpLiteral(host: String): Boolean =
            ':' in host || host.all { it in '0'..'9' || it == '.' }

        private fun isSafeHeaderName(name: String): Boolean = SAFE_HEADER_NAME.matches(name)

        private fun isSafeHeaderValue(value: String): Boolean =
            value.none { it == '\r' || it == '\n' || it == '\u0000' }
    }
}
