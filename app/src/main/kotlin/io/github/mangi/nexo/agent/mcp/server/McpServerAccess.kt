package io.github.mangi.nexo.agent.mcp.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.KeyChain
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager

/** Inbound identity is independent from all outbound MCP connection secrets and backups. */
internal class McpServerAccess(context: Context, private val testKey: (() -> SecretKey)? = null) {
    private val file = File(context.noBackupFilesDir, "local-mcp-token.v1")
    fun token(rotate: Boolean = false): String = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (file.isFile && !rotate) {
            val payload = file.readBytes()
            require(payload.size > 12)
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, payload, 0, 12))
            return@synchronized cipher.doFinal(payload, 12, payload.size - 12).decodeToString()
        }
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val payload = cipher.iv + cipher.doFinal(token.toByteArray())
        file.replaceMcpData(payload)
        token
    }

    private fun key(create: Boolean): SecretKey {
        testKey?.let { return it() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    companion object {
        private val lock = Any()
        private const val ALIAS = "nexo_local_mcp_key_v1"
        fun matches(secret: ByteArray, supplied: String): Boolean =
            secret.isNotEmpty() && MessageDigest.isEqual(secret, supplied.toByteArray())

        fun wifiAddress(context: Context): InetAddress {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val active = requireNotNull(manager.activeNetwork)
            require(manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
            return requireNotNull(manager.getLinkProperties(active)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress })
        }

        fun tls(context: Context, alias: String, address: InetAddress): SSLContext {
            val privateKey = requireNotNull(KeyChain.getPrivateKey(context, alias))
            val chain = requireNotNull(KeyChain.getCertificateChain(context, alias))
            val cert = chain.first()
            chain.forEach { it.checkValidity() }
            require(cert.subjectAlternativeNames?.any { it[0] == 7 && it[1] == address.hostAddress } == true)
            require(cert.extendedKeyUsage?.contains("1.3.6.1.5.5.7.3.1") != false)
            val manager = object : X509ExtendedKeyManager() {
                override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: java.net.Socket?) =
                    alias.takeIf { type == privateKey.algorithm }
                override fun getServerAliases(type: String, issuers: Array<out Principal>?) =
                    if (type == privateKey.algorithm) arrayOf(alias) else null
                override fun getCertificateChain(name: String) = chain.takeIf { name == alias }
                override fun getPrivateKey(name: String) = privateKey.takeIf { name == alias }
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: java.net.Socket?): String? = null
            }
            return SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, SecureRandom()) }
        }
    }
}

/** Same-directory atomic replacement with read-back. File.renameTo may silently keep old contents. */
internal fun File.replaceMcpData(payload: ByteArray) {
    val temp = File.createTempFile("mcp-", ".new", requireNotNull(parentFile))
    try {
        temp.outputStream().use { it.write(payload); it.fd.sync() }
        Files.move(temp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        check(readBytes().contentEquals(payload))
    } finally {
        temp.delete()
    }
}
