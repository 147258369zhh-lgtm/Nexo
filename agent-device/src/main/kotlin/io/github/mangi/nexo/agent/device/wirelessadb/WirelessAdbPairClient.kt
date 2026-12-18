package io.github.mangi.nexo.agent.device.wirelessadb

import java.io.DataInputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import org.conscrypt.Conscrypt

data class WirelessAdbIdentity(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
) {
    fun certificatePem(): String = pem("CERTIFICATE", certificate.encoded)

    private fun pem(type: String, encoded: ByteArray): String = buildString {
        append("-----BEGIN ").append(type).append("-----\n")
        append(Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(encoded))
        append("\n-----END ").append(type).append("-----\n")
    }
}

object WirelessAdbPairClient {
    private const val FRAME_VERSION = 1
    private const val SPAKE2_MESSAGE = 0
    private const val PEER_INFO = 1
    private const val ADB_RSA_PUBLIC_KEY = 0
    private const val ADB_DEVICE_GUID = 1
    private const val PEER_INFO_BYTES = 8192
    private const val EXPORTED_KEY_BYTES = 64
    private const val PAIRING_LABEL = "adb-label\u0000"
    private const val PAIRING_KEY_INFO = "adb pairing_auth aes-128-gcm key"

    fun pair(
        port: Int,
        code: CharArray,
        identity: WirelessAdbIdentity,
        socketFactory: () -> Socket,
        onPaired: (String) -> Unit,
    ): PairResult {
        if (port !in 1..65535) return PairResult.InvalidPort
        if (code.size != 6 || code.any { it !in '0'..'9' }) return PairResult.InvalidCode

        val password = ByteArray(code.size + EXPORTED_KEY_BYTES)
        var exportedKey = ByteArray(0)
        var keyMaterial = ByteArray(0)
        var aesKey = ByteArray(0)
        val spake = Spake2.newClient()
        return try {
            val socket = connectLoopback(port, socketFactory)
            socket.use { rawSocket ->
                rawSocket.soTimeout = SOCKET_TIMEOUT_MS
                val tlsSocket = createPairingSocket(rawSocket, port, identity)
                tlsSocket.use { secureSocket ->
                    secureSocket.enabledProtocols = arrayOf("TLSv1.3")
                    secureSocket.soTimeout = SOCKET_TIMEOUT_MS
                    secureSocket.startHandshake()
                    exportedKey = Conscrypt.exportKeyingMaterial(
                        secureSocket,
                        PAIRING_LABEL,
                        null,
                        EXPORTED_KEY_BYTES,
                    )
                    if (exportedKey.size != EXPORTED_KEY_BYTES) return PairResult.ProtocolFailure
                    for (index in code.indices) password[index] = code[index].code.toByte()
                    System.arraycopy(exportedKey, 0, password, code.size, exportedKey.size)

                    val input = DataInputStream(secureSocket.inputStream)
                    val output = secureSocket.outputStream
                    writeFrame(output, SPAKE2_MESSAGE, spake.generateMsg(password))
                    val serverMessage = readFrame(input) ?: return PairResult.Timeout
                    if (serverMessage.type != SPAKE2_MESSAGE) return PairResult.ProtocolFailure
                    keyMaterial = spake.processMsg(serverMessage.payload, EXPORTED_KEY_BYTES)
                    aesKey = hkdfSha256(keyMaterial, PAIRING_KEY_INFO.toByteArray(StandardCharsets.US_ASCII), 16)

                    val publicKey = identity.certificate.publicKey as? RSAPublicKey
                        ?: return PairResult.UnsupportedIdentity
                    val peerInfo = ByteArray(PEER_INFO_BYTES)
                    peerInfo[0] = ADB_RSA_PUBLIC_KEY.toByte()
                    val publicKeyLine = adbPublicKeyLine(publicKey)
                    if (publicKeyLine.size >= peerInfo.size) return PairResult.ProtocolFailure
                    System.arraycopy(publicKeyLine, 0, peerInfo, 1, publicKeyLine.size)
                    writeFrame(output, PEER_INFO, AesGcmBox(aesKey).encrypt(peerInfo))

                    val response = readFrame(input) ?: return PairResult.Timeout
                    if (response.type != PEER_INFO) return PairResult.ProtocolFailure
                    val peerResponse = runCatching { AesGcmBox(aesKey).decrypt(response.payload) }
                        .getOrNull() ?: return PairResult.PairingRejected
                    if (peerResponse.size != PEER_INFO_BYTES || peerResponse[0].toInt() != ADB_DEVICE_GUID) {
                        return PairResult.ProtocolFailure
                    }
                    val end = peerResponse.indexOf(0)
                    if (end <= 1) return PairResult.ProtocolFailure
                    val guid = peerResponse.copyOfRange(1, end).toString(StandardCharsets.US_ASCII)
                    if (!isAdbDeviceGuid(guid)) return PairResult.ProtocolFailure
                    onPaired(guid)
                    PairResult.Paired
                }
            }
        } catch (failure: java.net.SocketTimeoutException) {
            PairResult.Timeout
        } catch (failure: javax.net.ssl.SSLException) {
            PairResult.TlsFailure
        } catch (failure: java.io.IOException) {
            PairResult.ConnectionFailure
        } catch (failure: Exception) {
            PairResult.ProtocolFailure
        } finally {
            Arrays.fill(password, 0)
            Arrays.fill(exportedKey, 0)
            Arrays.fill(keyMaterial, 0)
            Arrays.fill(aesKey, 0)
            spake.destroy()
            Arrays.fill(code, '\u0000')
        }
    }

    private fun connectLoopback(port: Int, socketFactory: () -> Socket): Socket {
        var lastFailure: Exception? = null
        for (host in LOOPBACK_ADDRESSES) {
            val socket = socketFactory()
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                return socket
            } catch (failure: Exception) {
                runCatching { socket.close() }
                lastFailure = failure
            }
        }
        throw lastFailure ?: java.io.IOException("Loopback connection failed")
    }

    private fun createPairingSocket(
        rawSocket: Socket,
        port: Int,
        identity: WirelessAdbIdentity,
    ): SSLSocket {
        val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
        context.init(
            arrayOf(identityKeyManager(identity)),
            arrayOf(TrustAllAdbServers),
            SecureRandom(),
        )
        return (context.socketFactory.createSocket(
            rawSocket,
            rawSocket.inetAddress.hostAddress,
            port,
            true,
        ) as SSLSocket).apply { useClientMode = true }
    }

    private fun identityKeyManager(identity: WirelessAdbIdentity): X509KeyManager {
        val chain = arrayOf(identity.certificate)
        return object : X509KeyManager {
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = IDENTITY_ALIAS
            override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = null
            override fun getCertificateChain(alias: String?) = if (alias == IDENTITY_ALIAS) chain else null
            override fun getPrivateKey(alias: String?) = if (alias == IDENTITY_ALIAS) identity.privateKey else null
            override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf(IDENTITY_ALIAS)
            override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = null
        }
    }

    private fun writeFrame(output: OutputStream, type: Int, payload: ByteArray) {
        require(payload.size <= MAX_FRAME_BYTES)
        val header = byteArrayOf(
            FRAME_VERSION.toByte(),
            type.toByte(),
            (payload.size ushr 24).toByte(),
            (payload.size ushr 16).toByte(),
            (payload.size ushr 8).toByte(),
            payload.size.toByte(),
        )
        output.write(header)
        output.write(payload)
        output.flush()
    }

    private fun readFrame(input: DataInputStream): PairingFrame? {
        val header = ByteArray(6)
        try {
            input.readFully(header)
        } catch (_: java.io.EOFException) {
            return null
        }
        if ((header[0].toInt() and 0xff) != FRAME_VERSION) return null
        val length = ((header[2].toInt() and 0xff) shl 24) or
            ((header[3].toInt() and 0xff) shl 16) or
            ((header[4].toInt() and 0xff) shl 8) or
            (header[5].toInt() and 0xff)
        if (length !in 1..MAX_FRAME_BYTES) return null
        val payload = ByteArray(length)
        input.readFully(payload)
        return PairingFrame(header[1].toInt() and 0xff, payload)
    }

    private fun hkdfSha256(inputKey: ByteArray, info: ByteArray, outputBytes: Int): ByteArray {
        val extract = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        }
        val pseudorandomKey = extract.doFinal(inputKey)
        return try {
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(pseudorandomKey, "HmacSHA256"))
                update(info)
                update(1.toByte())
                doFinal().copyOf(outputBytes)
            }
        } finally {
            Arrays.fill(pseudorandomKey, 0)
        }
    }

    private fun adbPublicKeyLine(publicKey: RSAPublicKey): ByteArray {
        val modulus = publicKey.modulus
        val exponent = publicKey.publicExponent
        val androidKey = ByteArray(4 + 4 + RSA_MODULUS_BYTES * 2 + 4)
        var offset = 0
        offset = writeLeU32(androidKey, offset, RSA_WORDS.toLong())
        val modulusLowWord = modulus.and(WORD_MASK).longValueExact()
        val inverse = BigInteger.valueOf(modulusLowWord).modInverse(WORD_MODULUS)
        offset = writeLeU32(androidKey, offset, (WORD_MODULUS - inverse).mod(WORD_MODULUS).toLong())
        offset = writeLePadded(androidKey, offset, modulus, RSA_MODULUS_BYTES)
        offset = writeLePadded(
            androidKey,
            offset,
            BigInteger.ONE.shiftLeft(RSA_MODULUS_BYTES * 16).mod(modulus),
            RSA_MODULUS_BYTES,
        )
        writeLeU32(androidKey, offset, exponent.longValueExact())
        val keyText = Base64.getEncoder().encodeToString(androidKey) + " nexo@android"
        return keyText.toByteArray(StandardCharsets.US_ASCII)
    }

    private fun writeLePadded(destination: ByteArray, offset: Int, number: BigInteger, byteCount: Int): Int {
        val bigEndian = number.toByteArray().let { bytes ->
            if (bytes.size > byteCount && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        }
        require(bigEndian.size <= byteCount)
        for (index in 0 until byteCount) {
            destination[offset + index] = bigEndian.getOrNull(bigEndian.lastIndex - index) ?: 0.toByte()
        }
        return offset + byteCount
    }

    private fun writeLeU32(destination: ByteArray, offset: Int, value: Long): Int {
        for (index in 0 until 4) destination[offset + index] = (value ushr (8 * index)).toByte()
        return offset + 4
    }

    private data class PairingFrame(val type: Int, val payload: ByteArray)

    private class AesGcmBox(private val key: ByteArray) {
        private var sequence = 0L

        fun encrypt(payload: ByteArray): ByteArray = crypt(Cipher.ENCRYPT_MODE, payload)

        fun decrypt(payload: ByteArray): ByteArray = crypt(Cipher.DECRYPT_MODE, payload)

        private fun crypt(mode: Int, payload: ByteArray): ByteArray {
            val nonce = ByteArray(12)
            for (index in 0 until 8) nonce[index] = (sequence ushr (8 * index)).toByte()
            sequence += 1
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                doFinal(payload)
            }
        }
    }

    private object TrustAllAdbServers : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
    }

    enum class PairResult {
        Paired,
        InvalidPort,
        InvalidCode,
        PairingServiceNotFound,
        Timeout,
        TlsFailure,
        PairingRejected,
        ConnectionFailure,
        UnsupportedIdentity,
        LocalNetworkPermissionRequired,
        ProtocolFailure,
    }

    fun isAdbDeviceGuid(value: String): Boolean =
        value.startsWith("adb-") && value.length in 5..63 && value.all { it in '!'..'~' }

    private const val IDENTITY_ALIAS = WIRELESS_ADB_KEYSTORE_ALIAS
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val SOCKET_TIMEOUT_MS = 8_000
    private const val MAX_FRAME_BYTES = 16 * 1024
    private const val RSA_MODULUS_BYTES = 256
    private const val RSA_WORDS = 64
    private val WORD_MODULUS = BigInteger.ONE.shiftLeft(32)
    private val WORD_MASK = WORD_MODULUS.subtract(BigInteger.ONE)
    private val LOOPBACK_ADDRESSES = listOf(
        InetAddress.getByName("127.0.0.1"),
        InetAddress.getByName("::1"),
    )
}
