package io.github.mangi.nexo.agent.device.wirelessadb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

const val WIRELESS_ADB_KEYSTORE_ALIAS = "nexo_wireless_adb_identity"

class WirelessAdbIdentityStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun isPaired(): Boolean = deviceGuid() != null && loadIdentity() != null

    fun isEnabled(): Boolean = isEnabledByUser() && isPaired()

    fun isEnabledByUser(): Boolean = preferences.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_ENABLED, enabled && isPaired()).apply()
    }

    fun markPaired(guid: String): Boolean {
        require(WirelessAdbPairClient.isAdbDeviceGuid(guid))
        return preferences.edit().putString(KEY_DEVICE_GUID, guid).putBoolean(KEY_ENABLED, true).commit()
    }

    fun deviceGuid(): String? = preferences.getString(KEY_DEVICE_GUID, null)
        ?.takeIf(WirelessAdbPairClient::isAdbDeviceGuid)

    fun identityForPairing(): WirelessAdbIdentity = loadIdentity()
        ?.takeIf { deviceGuid() != null || supportsTlsSigning(it) }
        ?: createIdentity()

    private fun supportsTlsSigning(identity: WirelessAdbIdentity): Boolean = runCatching {
        val info = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
            .getKeySpec(identity.privateKey, KeyInfo::class.java)
        KeyProperties.DIGEST_NONE in info.digests &&
            KeyProperties.ENCRYPTION_PADDING_NONE in info.encryptionPaddings
    }.getOrDefault(false)

    fun loadIdentity(): WirelessAdbIdentity? = runCatching {
        val keyStore = keyStore()
        val privateKey = keyStore.getKey(WIRELESS_ADB_KEYSTORE_ALIAS, null) as? java.security.PrivateKey
            ?: return null
        val certificate = keyStore.getCertificate(WIRELESS_ADB_KEYSTORE_ALIAS) as? X509Certificate
            ?: return null
        WirelessAdbIdentity(privateKey, certificate)
    }.getOrNull()

    fun forget(): Boolean {
        val settingsCleared = preferences.edit().putBoolean(KEY_ENABLED, false).remove(KEY_DEVICE_GUID).commit()
        val keyDeleted = runCatching {
            val keyStore = keyStore()
            if (keyStore.containsAlias(WIRELESS_ADB_KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(WIRELESS_ADB_KEYSTORE_ALIAS)
            }
            !keyStore.containsAlias(WIRELESS_ADB_KEYSTORE_ALIAS)
        }.getOrDefault(false)
        return settingsCleared && keyDeleted
    }

    private fun createIdentity(): WirelessAdbIdentity {
        val keyStore = keyStore()
        if (keyStore.containsAlias(WIRELESS_ADB_KEYSTORE_ALIAS)) {
            keyStore.deleteEntry(WIRELESS_ADB_KEYSTORE_ALIAS)
        }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(
                WIRELESS_ADB_KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setKeySize(2048)
                // Conscrypt signs TLS 1.3 CertificateVerify with an already padded RSA block.
                // Android Keystore treats private-key ENCRYPT_MODE without padding as raw signing.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setSignaturePaddings(
                    KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                    KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                )
                .setCertificateSubject(X500Principal("CN=Nexo Wireless Debugging"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis().coerceAtLeast(1L)))
                .setCertificateNotBefore(Date(CERTIFICATE_NOT_BEFORE_MS))
                .setCertificateNotAfter(Date(System.currentTimeMillis() + CERTIFICATE_VALIDITY_MS))
                .setUserAuthenticationRequired(false)
                .build(),
        )
        generator.generateKeyPair()
        return requireNotNull(loadIdentity()) { "Android Keystore did not retain the ADB identity" }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PREFERENCES_NAME = "wireless_adb"
        const val KEY_ENABLED = "enabled"
        const val KEY_DEVICE_GUID = "device_guid"
        const val CERTIFICATE_NOT_BEFORE_MS = 946684800000L
        const val CERTIFICATE_VALIDITY_MS = 10L * 365 * 24 * 60 * 60 * 1000
    }
}
