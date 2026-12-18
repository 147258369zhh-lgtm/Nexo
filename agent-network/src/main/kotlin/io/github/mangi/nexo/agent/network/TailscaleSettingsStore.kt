package io.github.mangi.nexo.agent.network

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TailscaleSettings(
    val enabled: Boolean = false,
    val hostname: String = DEFAULT_HOSTNAME,
    val controlUrl: String = "",
    val routeAllTraffic: Boolean = false,
    val routeModels: Boolean = true,
    val routeBrowser: Boolean = true,
    val routeConnectors: Boolean = true,
    val routeRemoteDev: Boolean = true,
    val hasAuthKey: Boolean = false,
) {
    companion object {
        const val DEFAULT_HOSTNAME = "nexo-android"
    }
}

/**
 * Persists global Tailscale configuration and stores optional AuthKeys encrypted with
 * an Android Keystore AES-256-GCM key (never plaintext on disk).
 */
class TailscaleSettingsStore(
    context: Context,
    private val keyProvider: ((Boolean) -> SecretKey)? = null,
) {
    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val mutableSettings = MutableStateFlow(readSettingsLocked())
    val settings: StateFlow<TailscaleSettings> = mutableSettings.asStateFlow()

    fun current(): TailscaleSettings = synchronized(lock) {
        readSettingsLocked().also { mutableSettings.value = it }
    }

    fun update(transform: (TailscaleSettings) -> TailscaleSettings): TailscaleSettings = synchronized(lock) {
        val current = readSettingsLocked()
        val rawNext = transform(current)
        val sanitized = rawNext.copy(
            hostname = sanitizeHostname(rawNext.hostname),
            controlUrl = sanitizeControlUrl(rawNext.controlUrl),
            hasAuthKey = !prefs.getString(KEY_ENCRYPTED_AUTH_KEY, null).isNullOrBlank(),
        )
        prefs.edit()
            .putBoolean(KEY_ENABLED, sanitized.enabled)
            .putString(KEY_HOSTNAME, sanitized.hostname)
            .putString(KEY_CONTROL_URL, sanitized.controlUrl)
            .putBoolean(KEY_ROUTE_ALL, sanitized.routeAllTraffic)
            .putBoolean(KEY_ROUTE_MODELS, sanitized.routeModels)
            .putBoolean(KEY_ROUTE_BROWSER, sanitized.routeBrowser)
            .putBoolean(KEY_ROUTE_CONNECTORS, sanitized.routeConnectors)
            .putBoolean(KEY_ROUTE_REMOTE_DEV, sanitized.routeRemoteDev)
            .apply()
        mutableSettings.value = sanitized
        sanitized
    }

    fun saveAuthKey(rawKey: String) = synchronized(lock) {
        val trimmed = rawKey.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_AUTH_KEY_LEN && trimmed.none(Char::isWhitespace)) {
            "AuthKey 格式无效"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(create = true))
        val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        check(
            prefs.edit()
                .putString(KEY_ENCRYPTED_AUTH_KEY, Base64.encodeToString(payload, Base64.NO_WRAP))
                .commit(),
        ) { "Tailscale AuthKey 保存失败" }
        mutableSettings.value = readSettingsLocked()
    }

    fun loadAuthKey(): String? = synchronized(lock) {
        val encoded = prefs.getString(KEY_ENCRYPTED_AUTH_KEY, null)?.takeIf(String::isNotBlank)
            ?: return@synchronized null
        val payload = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull()
            ?: return@synchronized null
        if (payload.size <= GCM_IV_BYTES) return@synchronized null
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(create = false),
                GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
            )
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
                .toString(Charsets.UTF_8)
                .takeIf(String::isNotBlank)
        }.getOrNull()
    }

    fun clearAuthKey() = synchronized(lock) {
        prefs.edit().remove(KEY_ENCRYPTED_AUTH_KEY).commit()
        mutableSettings.value = readSettingsLocked()
    }

    private fun readSettingsLocked(): TailscaleSettings = TailscaleSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        hostname = sanitizeHostname(prefs.getString(KEY_HOSTNAME, TailscaleSettings.DEFAULT_HOSTNAME).orEmpty()),
        controlUrl = sanitizeControlUrl(prefs.getString(KEY_CONTROL_URL, "").orEmpty()),
        routeAllTraffic = prefs.getBoolean(KEY_ROUTE_ALL, false),
        routeModels = prefs.getBoolean(KEY_ROUTE_MODELS, true),
        routeBrowser = prefs.getBoolean(KEY_ROUTE_BROWSER, true),
        routeConnectors = prefs.getBoolean(KEY_ROUTE_CONNECTORS, true),
        routeRemoteDev = prefs.getBoolean(KEY_ROUTE_REMOTE_DEV, true),
        hasAuthKey = !prefs.getString(KEY_ENCRYPTED_AUTH_KEY, null).isNullOrBlank(),
    )

    private fun secretKey(create: Boolean): SecretKey = synchronized(KEY_LOCK) {
        keyProvider?.let { return it(create) }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Tailscale 凭据密钥不可用，请重新填写 AuthKey" }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private val KEY_LOCK = Any()
        private const val PREFS_NAME = "nexo_tailscale_settings"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "nexo_tailscale_authkey_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val MAX_AUTH_KEY_LEN = 256

        private const val KEY_ENABLED = "enabled"
        private const val KEY_HOSTNAME = "hostname"
        private const val KEY_CONTROL_URL = "control_url"
        private const val KEY_ROUTE_ALL = "route_all_traffic"
        private const val KEY_ROUTE_MODELS = "route_models"
        private const val KEY_ROUTE_BROWSER = "route_browser"
        private const val KEY_ROUTE_CONNECTORS = "route_connectors"
        private const val KEY_ROUTE_REMOTE_DEV = "route_remote_dev"
        private const val KEY_ENCRYPTED_AUTH_KEY = "encrypted_auth_key"

        fun sanitizeHostname(raw: String): String {
            val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9-]"), "-").trim('-').take(63)
            return cleaned.ifEmpty { TailscaleSettings.DEFAULT_HOSTNAME }
        }

        fun sanitizeControlUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            ) {
                trimmed
            } else {
                ""
            }
        }
    }
}
