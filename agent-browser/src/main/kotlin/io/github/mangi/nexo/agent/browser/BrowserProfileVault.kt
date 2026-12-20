package io.github.mangi.nexo.agent.browser

import io.github.mangi.nexo.core.TinkEnvelope

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Single cookie entry captured for profile isolation or authorized export. */
data class BrowserCookieEntry(
    val domain: String,
    val name: String,
    val value: String,
    val path: String = "/",
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val sameSite: String? = null,
    val expiresEpochSec: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("domain", domain)
        put("name", name)
        put("value", value)
        put("path", path)
        put("secure", secure)
        put("http_only", httpOnly)
        sameSite?.let { put("same_site", it) }
        expiresEpochSec?.let { put("expires", it) }
    }

    companion object {
        fun fromJson(json: JSONObject): BrowserCookieEntry? {
            val domain = json.optString("domain").trim().lowercase(Locale.ROOT)
            val name = json.optString("name").trim()
            if (domain.isEmpty() || name.isEmpty()) return null
            return BrowserCookieEntry(
                domain = domain,
                name = name,
                value = json.optString("value"),
                path = json.optString("path", "/").ifBlank { "/" },
                secure = json.optBoolean("secure", false),
                httpOnly = json.optBoolean("http_only", false),
                sameSite = json.optString("same_site").trim().takeIf(String::isNotEmpty),
                expiresEpochSec = if (json.has("expires") && !json.isNull("expires")) json.optLong("expires") else null,
            )
        }
    }
}

/** Non-sensitive profile metadata returned to callers/models (never contains raw cookie values). */
data class BrowserProfileMetadata(
    val name: String,
    val domains: List<String>,
    val cookieCount: Int,
    val updatedAtMs: Long,
    val active: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("domains", JSONArray(domains))
        .put("cookie_count", cookieCount)
        .put("updated_at_ms", updatedAtMs)
        .put("active", active)
}

/** Key provider abstraction for AES-256-GCM encryption at rest. */
interface BrowserVaultKeyProvider {
    fun getOrCreateKey(): SecretKey
    fun existingKey(): SecretKey = getOrCreateKey()
}

/** Production AndroidKeyStore-backed AES-256-GCM master key provider. */
class AndroidKeyStoreVaultKeyProvider(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : BrowserVaultKeyProvider {
    override fun getOrCreateKey(): SecretKey = TinkEnvelope.androidKey(keyAlias, true)
    override fun existingKey(): SecretKey = TinkEnvelope.androidKey(keyAlias, false)

    companion object {
        const val DEFAULT_KEY_ALIAS = "nexo_browser_profile_vault_v1"
    }
}

/** Cookie store backend seam wrapping [CookieManager] in production and fakes in tests. */
interface BrowserCookieStoreAdapter {
    fun getCookiesForDomain(domain: String): List<BrowserCookieEntry>
    fun setCookiesForDomain(domain: String, cookies: List<BrowserCookieEntry>)
    fun clearAllCookies()
    fun flush()
}

/** Production [CookieManager] adapter enforcing [BrowserCookieIsolation] boundaries. */
class WebViewCookieStoreAdapter(
    private val cookieManagerProvider: () -> CookieManager = { CookieManager.getInstance() },
) : BrowserCookieStoreAdapter {
    override fun getCookiesForDomain(domain: String): List<BrowserCookieEntry> {
        val cleanDomain = normalizeDomain(domain) ?: return emptyList()
        if (BrowserCookieIsolation.isForbiddenMainBrowserHost(cleanDomain)) return emptyList()
        val cm = runCatching { cookieManagerProvider() }.getOrNull() ?: return emptyList()
        val scheme = if (BrowserCookieIsolation.isLoopbackHost(cleanDomain)) "http" else "https"
        val urlHost = formatUrlHost(cleanDomain)
        val primaryUrl = "$scheme://$urlHost/"
        val raw = runCatching { cm.getCookie(primaryUrl) }.getOrNull()
            ?: if (scheme == "https") runCatching { cm.getCookie("http://$urlHost/") }.getOrNull() else null
        return parseCookieHeader(cleanDomain, raw, secureDefault = scheme == "https")
    }

    override fun setCookiesForDomain(domain: String, cookies: List<BrowserCookieEntry>) {
        val cleanDomain = normalizeDomain(domain) ?: return
        if (BrowserCookieIsolation.isForbiddenMainBrowserHost(cleanDomain)) return
        val cm = runCatching { cookieManagerProvider() }.getOrNull() ?: return
        val scheme = if (BrowserCookieIsolation.isLoopbackHost(cleanDomain)) "http" else "https"
        val targetUrl = "$scheme://${formatUrlHost(cleanDomain)}/"
        cookies.forEach { cookie ->
            val header = buildSetCookieHeader(cookie, cleanDomain)
            runCatching { cm.setCookie(targetUrl, header) }
        }
    }

    override fun clearAllCookies() {
        val cm = runCatching { cookieManagerProvider() }.getOrNull() ?: return
        val latch = CountDownLatch(1)
        runCatching {
            cm.removeAllCookies { latch.countDown() }
            latch.await(5L, TimeUnit.SECONDS)
        }
    }

    override fun flush() {
        runCatching { cookieManagerProvider().flush() }
    }

    companion object {
        fun parseCookieHeader(domain: String, rawHeader: String?, secureDefault: Boolean = true): List<BrowserCookieEntry> {
            if (rawHeader.isNullOrBlank()) return emptyList()
            val seen = LinkedHashMap<String, BrowserCookieEntry>()
            rawHeader.split(';').forEach { segment ->
                val trimmed = segment.trim()
                if (trimmed.isEmpty()) return@forEach
                val eq = trimmed.indexOf('=')
                if (eq <= 0) return@forEach
                val name = trimmed.substring(0, eq).filterNot(Char::isISOControl).trim()
                val value = trimmed.substring(eq + 1).filterNot(Char::isISOControl).trim()
                if (name.isNotEmpty()) {
                    seen[name] = BrowserCookieEntry(
                        domain = domain,
                        name = name,
                        value = value,
                        path = "/",
                        secure = secureDefault,
                    )
                }
            }
            return seen.values.toList()
        }

        internal fun buildSetCookieHeader(cookie: BrowserCookieEntry, fallbackDomain: String): String = buildString {
            append(cookie.name).append('=').append(cookie.value)
            append("; Path=").append(cookie.path.ifBlank { "/" })
            val dom = cookie.domain.ifBlank { fallbackDomain }
            if (!BrowserCookieIsolation.isLoopbackHost(dom)) {
                append("; Domain=").append(dom)
            }
            if (cookie.secure) append("; Secure")
            if (cookie.httpOnly) append("; HttpOnly")
            cookie.sameSite?.takeIf(String::isNotBlank)?.let { append("; SameSite=").append(it) }
        }

        internal fun formatUrlHost(domain: String): String =
            if (':' in domain && !domain.startsWith("[")) "[$domain]" else domain

        internal fun normalizeDomain(raw: String): String? {
            val trimmed = raw.trim().lowercase(Locale.ROOT)
            if (trimmed.isEmpty() || '*' in trimmed || '?' in trimmed || '/' in trimmed || trimmed.any(Char::isWhitespace)) {
                return null
            }
            val cleaned = trimmed.removePrefix(".")
            if (cleaned.isEmpty() || cleaned.length > 253) return null
            val unbracketed = cleaned.removePrefix("[").removeSuffix("]")
            if (cleaned == "localhost" || cleaned == "127.0.0.1" || unbracketed == "::1") return unbracketed
            return cleaned.takeIf { DOMAIN_PATTERN.matches(it) }
        }

        private val DOMAIN_PATTERN = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$")
    }
}

/**
 * Multi-Profile Cookie Vault with AES-256-GCM encryption at rest.
 *
 * Manages isolated named browser profiles (`default`, `work`, `personal`, or custom `[a-z0-9_-]{1,32}`),
 * persisting encrypted per-profile snapshots under `filesDir/browser_profiles/` (zero SQLite `.db`).
 */
class BrowserProfileVault(
    private val vaultDir: File,
    private val keyProvider: BrowserVaultKeyProvider = AndroidKeyStoreVaultKeyProvider(),
    private val cookieAdapter: BrowserCookieStoreAdapter = WebViewCookieStoreAdapter(),
    private val secureRandom: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    fun activeProfileName(): String = synchronized(lock) {
        loadMeta().activeProfile
    }

    /** Captures live cookies for [domains] (or [activeUrl] host) and persists encrypted under [profileName]. */
    fun saveProfile(
        profileName: String,
        domains: List<String> = emptyList(),
        activeUrl: String? = null,
    ): BrowserProfileMetadata = synchronized(lock) {
        val name = requireValidProfileName(profileName)
        val targetDomains = resolveTargetDomains(domains, activeUrl)
        val collected = mutableListOf<BrowserCookieEntry>()
        targetDomains.forEach { domain ->
            collected += cookieAdapter.getCookiesForDomain(domain)
        }
        val now = clock()
        val payloadJson = JSONObject()
            .put("version", ENVELOPE_VERSION.toInt())
            .put("profile", name)
            .put("domains", JSONArray(targetDomains))
            .put("updated_at_ms", now)
            .put("cookies", JSONArray().apply { collected.forEach { put(it.toJson()) } })
            .toString()

        writeEncryptedProfile(name, payloadJson.toByteArray(Charsets.UTF_8))

        val meta = loadMeta()
        val entry = BrowserProfileMetadata(
            name = name,
            domains = targetDomains,
            cookieCount = collected.size,
            updatedAtMs = now,
            active = true,
        )
        meta.profiles[name] = entry
        meta.activeProfile = name
        saveMeta(meta)
        entry
    }

    /** Switches active browser profile: clears live WebView cookies, decrypts & restores target profile cookies. */
    fun switchProfile(
        profileName: String,
        autoSaveCurrentDomains: List<String> = emptyList(),
        activeUrl: String? = null,
    ): BrowserProfileMetadata = synchronized(lock) {
        val name = requireValidProfileName(profileName)
        val targetFile = profileFile(name)
        if (!targetFile.isFile) {
            throw BrowserSessionFailure("PROFILE_NOT_FOUND", "未找到浏览器配置档：$name")
        }
        val meta = loadMeta()
        val previous = meta.activeProfile
        if (previous != name && (autoSaveCurrentDomains.isNotEmpty() || !activeUrl.isNullOrBlank())) {
            val prevDomains = runCatching { resolveTargetDomains(autoSaveCurrentDomains, activeUrl) }.getOrDefault(emptyList())
            if (prevDomains.isNotEmpty() && isValidProfileName(previous)) {
                runCatching { saveProfile(previous, prevDomains, null) }
            }
        }
        val decrypted = readEncryptedProfile(name)
        val root = JSONObject(decrypted.toString(Charsets.UTF_8))
        val domainsArr = root.optJSONArray("domains") ?: JSONArray()
        val domains = (0 until domainsArr.length()).mapNotNull { i ->
            WebViewCookieStoreAdapter.normalizeDomain(domainsArr.optString(i))
        }.distinct()
        val cookiesArr = root.optJSONArray("cookies") ?: JSONArray()
        val cookies = buildList {
            for (i in 0 until cookiesArr.length()) {
                cookiesArr.optJSONObject(i)?.let(BrowserCookieEntry::fromJson)?.let(::add)
            }
        }
        cookieAdapter.clearAllCookies()
        cookies.groupBy { it.domain }.forEach { (domain, list) ->
            cookieAdapter.setCookiesForDomain(domain, list)
        }
        cookieAdapter.flush()

        val updatedMeta = loadMeta()
        val restored = BrowserProfileMetadata(
            name = name,
            domains = domains,
            cookieCount = cookies.size,
            updatedAtMs = root.optLong("updated_at_ms", clock()),
            active = true,
        )
        updatedMeta.profiles[name] = restored
        updatedMeta.activeProfile = name
        saveMeta(updatedMeta)
        restored
    }

    /** Returns non-sensitive metadata for all stored profiles (cookie values are NEVER exposed). */
    fun listProfiles(): List<BrowserProfileMetadata> = synchronized(lock) {
        val meta = loadMeta()
        meta.profiles.values.map { it.copy(active = it.name == meta.activeProfile) }
    }

    /** Permanently deletes an encrypted profile snapshot and its metadata entry. */
    fun deleteProfile(profileName: String): Boolean = synchronized(lock) {
        val name = requireValidProfileName(profileName)
        val file = profileFile(name)
        val deletedFile = if (file.exists()) file.delete() else false
        val meta = loadMeta()
        val removedMeta = meta.profiles.remove(name) != null
        if (meta.activeProfile == name) {
            meta.activeProfile = DEFAULT_PROFILE_NAME
        }
        if (removedMeta || deletedFile) saveMeta(meta)
        removedMeta || deletedFile
    }

    internal fun profileFile(name: String): File = File(vaultDir, "$name.enc")

    private val envelope = TinkEnvelope("browser-profiles") { create ->
        if (create) keyProvider.getOrCreateKey() else keyProvider.existingKey()
    }

    private fun writeEncryptedProfile(name: String, plaintext: ByteArray) {
        check(vaultDir.isDirectory || vaultDir.mkdirs())
        val encoded = envelope.sealRecord(name, plaintext)
        val target = profileFile(name)
        val tmp = File.createTempFile("profile-", ".tmp", vaultDir)
        try {
            restrictOwnerOnly(tmp)
            tmp.outputStream().use { it.write(encoded); it.fd.sync() }
            check(tmp.readBytes().contentEquals(encoded))
            java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            java.nio.file.Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun readEncryptedProfile(name: String): ByteArray {
        val raw = profileFile(name).readBytes()
        val legacy = !TinkEnvelope.isRecord(raw)
        if (legacy && (raw.size <= 1 + GCM_IV_BYTES + (GCM_TAG_BITS / 8) || raw[0] != ENVELOPE_VERSION)) {
            throw BrowserSessionFailure("PROFILE_CORRUPTED", "浏览器配置档已损坏或格式不支持")
        }
        return try {
            if (!legacy) return envelope.openRecord(name, raw)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider.existingKey(), GCMParameterSpec(GCM_TAG_BITS, raw, 1, GCM_IV_BYTES))
            val clear = cipher.doFinal(raw, 1 + GCM_IV_BYTES, raw.size - 1 - GCM_IV_BYTES)
            TinkEnvelope.migrateIfPossible { writeEncryptedProfile(name, clear) }
            clear
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
            throw BrowserSessionFailure("PROFILE_DECRYPT_FAILED", "无法解密浏览器配置档")
        }
    }

    private fun resolveTargetDomains(domains: List<String>, activeUrl: String?): List<String> {
        val out = LinkedHashSet<String>()
        domains.forEach { raw ->
            val clean = WebViewCookieStoreAdapter.normalizeDomain(raw)
                ?: throw BrowserSessionFailure("INVALID_ARGUMENT", "域名格式无效：$raw")
            if (BrowserCookieIsolation.isForbiddenMainBrowserHost(clean)) {
                throw BrowserSessionFailure("DOMAIN_FORBIDDEN", "禁止操作隔离登录域：$clean")
            }
            out += clean
        }
        if (out.isEmpty() && !activeUrl.isNullOrBlank()) {
            val host = BrowserCookieIsolation.extractHost(activeUrl)
            val clean = WebViewCookieStoreAdapter.normalizeDomain(host)
            if (clean != null && !BrowserCookieIsolation.isForbiddenMainBrowserHost(clean)) {
                out += clean
            }
        }
        if (out.isEmpty()) {
            throw BrowserSessionFailure("INVALID_ARGUMENT", "请提供至少一个有效域名或先打开目标网页")
        }
        return out.take(MAX_DOMAINS_PER_PROFILE)
    }

    private class MetaState(
        var activeProfile: String = DEFAULT_PROFILE_NAME,
        val profiles: LinkedHashMap<String, BrowserProfileMetadata> = linkedMapOf(),
    )

    private fun loadMeta(): MetaState {
        val file = File(vaultDir, META_FILE_NAME)
        if (!file.isFile) return MetaState()
        val root = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return MetaState()
        val active = root.optString("active_profile", DEFAULT_PROFILE_NAME).takeIf(::isValidProfileName) ?: DEFAULT_PROFILE_NAME
        val map = LinkedHashMap<String, BrowserProfileMetadata>()
        val arr = root.optJSONArray("profiles") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            if (!isValidProfileName(name)) continue
            val domArr = item.optJSONArray("domains") ?: JSONArray()
            val doms = (0 until domArr.length()).mapNotNull { idx -> domArr.optString(idx).takeIf(String::isNotBlank) }
            map[name] = BrowserProfileMetadata(
                name = name,
                domains = doms,
                cookieCount = item.optInt("cookie_count", 0).coerceAtLeast(0),
                updatedAtMs = item.optLong("updated_at_ms", 0L),
                active = name == active,
            )
        }
        return MetaState(active, map)
    }

    private fun saveMeta(meta: MetaState) {
        if (!vaultDir.exists()) vaultDir.mkdirs()
        val root = JSONObject()
            .put("active_profile", meta.activeProfile)
            .put(
                "profiles",
                JSONArray().apply {
                    meta.profiles.values.forEach { put(it.copy(active = it.name == meta.activeProfile).toJson()) }
                },
            )
        val target = File(vaultDir, META_FILE_NAME)
        val tmp = File(vaultDir, "$META_FILE_NAME.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(root.toString(), Charsets.UTF_8)
            runCatching { tmp.delete() }
        }
    }

    private fun restrictOwnerOnly(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    companion object {
        const val DEFAULT_PROFILE_NAME = "default"
        const val VAULT_DIR_NAME = "browser_profiles"
        private const val META_FILE_NAME = "profiles_meta.json"
        private const val CIPHER_TRANSFORM = "AES/GCM/NoPadding"
        private const val ENVELOPE_VERSION: Byte = 1
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val MAX_DOMAINS_PER_PROFILE = 32
        private val PROFILE_NAME_PATTERN = Regex("^[a-z0-9_-]{1,32}$")

        fun isValidProfileName(name: String): Boolean = PROFILE_NAME_PATTERN.matches(name.trim())

        fun requireValidProfileName(raw: String): String {
            val trimmed = raw.trim()
            if (!isValidProfileName(trimmed)) {
                throw BrowserSessionFailure("INVALID_ARGUMENT", "配置档名称无效，仅允许 1-32 位小写字母、数字、_ 或 -")
            }
            return trimmed
        }

        fun defaultFor(context: Context): BrowserProfileVault =
            BrowserProfileVault(File(context.filesDir, VAULT_DIR_NAME))
    }
}
