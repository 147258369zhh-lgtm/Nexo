package io.github.mangi.nexo.agent.device.privileged

import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcRequest
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

data class PrivilegedBootstrapConfig(
    val token: String,
    val socketName: String,
    val expectedClientUid: Int,
    val parentPid: Int,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    val allowLoopbackFallback: Boolean = true,
) {
    init {
        require(token.isNotBlank()) { "Bootstrap token must not be blank" }
        require(idleTimeoutMs > 0L) { "idleTimeoutMs must be positive" }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 300_000L
    }
}

data class PrivilegedReadyInfo(
    val uid: Int,
    val pid: Int,
    val tier: PrivilegedTier,
    val transport: String,
    val socketName: String = "",
    val tcpPort: Int = -1,
)

/**
 * 4-byte big-endian length-prefixed UTF-8 JSON framing with constant-time 256-bit
 * token validation and 16 MiB maximum frame cap for `NexoPrivilegedServer`.
 */
object PrivilegedRpcFraming {
    const val MAX_FRAME_BYTES: Int = 16 * 1024 * 1024
    const val READY_PREFIX: String = "NEXO_PRIV_READY:"
    const val ERROR_PREFIX: String = "NEXO_PRIV_ERROR:"
    private val secureRandom = SecureRandom()

    fun generateTokenHex(byteLength: Int = 32): String {
        require(byteLength in 16..64) { "Token byteLength must be in 16..64" }
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        val out = StringBuilder(byteLength * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0f])
        }
        return out.toString()
    }

    fun constantTimeTokenEquals(expected: String, actual: String): Boolean {
        if (expected.isEmpty() || actual.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            actual.toByteArray(StandardCharsets.UTF_8),
        )
    }

    @Throws(IOException::class)
    fun writeFrame(output: OutputStream, payload: ByteArray) {
        if (payload.isEmpty() || payload.size > MAX_FRAME_BYTES) {
            throw IOException("Privileged RPC frame size out of bounds: ${payload.size}")
        }
        val length = payload.size
        val header = byteArrayOf(
            ((length ushr 24) and 0xff).toByte(),
            ((length ushr 16) and 0xff).toByte(),
            ((length ushr 8) and 0xff).toByte(),
            (length and 0xff).toByte(),
        )
        output.write(header)
        output.write(payload)
        output.flush()
    }

    @Throws(IOException::class)
    fun readFrame(input: InputStream, maxBytes: Int = MAX_FRAME_BYTES): ByteArray? {
        require(maxBytes in 1..MAX_FRAME_BYTES)
        val first = input.read()
        if (first < 0) return null
        val rest = ByteArray(3)
        readFully(input, rest)
        val length = ((first and 0xff) shl 24) or
            ((rest[0].toInt() and 0xff) shl 16) or
            ((rest[1].toInt() and 0xff) shl 8) or
            (rest[2].toInt() and 0xff)
        if (length <= 0 || length > maxBytes) {
            throw IOException("Privileged RPC frame length out of bounds: $length")
        }
        val payload = ByteArray(length)
        readFully(input, payload)
        return payload
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        if (input is DataInputStream) {
            input.readFully(target)
            return
        }
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) throw EOFException("Unexpected EOF while reading privileged RPC frame")
            offset += read
        }
    }

    fun encodeRequest(request: PrivilegedRpcRequest): ByteArray {
        val paramsJson = JSONObject()
        request.params.forEach { (k, v) -> paramsJson.put(k, v) }
        val json = JSONObject()
            .put("request_id", request.requestId)
            .put("op", request.op.wireName)
            .put("token", request.token)
            .put("timeout_ms", request.timeoutMs)
            .put("params", paramsJson)
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeRequest(bytes: ByteArray): PrivilegedRpcRequest {
        val json = JSONObject(bytes.toString(StandardCharsets.UTF_8))
        val requestId = json.getString("request_id")
        val opWire = json.getString("op")
        val op = PrivilegedRpcOp.fromWireName(opWire)
            ?: throw IllegalArgumentException("Unknown RPC op: $opWire")
        val token = json.optString("token", "")
        val timeoutMs = json.optLong("timeout_ms", PrivilegedRpcRequest.DEFAULT_TIMEOUT_MS)
            .coerceAtLeast(100L)
        val paramsObj = json.optJSONObject("params")
        val params = linkedMapOf<String, String>()
        if (paramsObj != null) {
            val keys = paramsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                params[key] = paramsObj.optString(key, "")
            }
        }
        return PrivilegedRpcRequest(
            requestId = requestId,
            op = op,
            token = token,
            params = params,
            timeoutMs = timeoutMs,
        )
    }

    fun encodeResponse(response: PrivilegedRpcResponse): ByteArray {
        val payloadJson = JSONObject()
        response.payload.forEach { (k, v) -> payloadJson.put(k, v) }
        val json = JSONObject()
            .put("request_id", response.requestId)
            .put("ok", response.ok)
            .put("code", response.code)
            .put("message", response.message)
            .put("uid", response.uid)
            .put("latency_ms", response.latencyMs)
            .put("outcome_unknown", response.outcomeUnknown)
            .put("payload", payloadJson)
        if (response.binaryBase64 != null) {
            json.put("binary_base64", response.binaryBase64)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeResponse(bytes: ByteArray): PrivilegedRpcResponse {
        val json = JSONObject(bytes.toString(StandardCharsets.UTF_8))
        val payloadObj = json.optJSONObject("payload")
        val payload = linkedMapOf<String, String>()
        if (payloadObj != null) {
            val keys = payloadObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                payload[key] = payloadObj.optString(key, "")
            }
        }
        val binary = if (json.has("binary_base64") && !json.isNull("binary_base64")) {
            json.getString("binary_base64")
        } else {
            null
        }
        return PrivilegedRpcResponse(
            requestId = json.optString("request_id", ""),
            ok = json.optBoolean("ok", false),
            code = json.optString("code", ""),
            message = json.optString("message", ""),
            payload = payload,
            binaryBase64 = binary,
            uid = json.optInt("uid", -1),
            latencyMs = json.optLong("latency_ms", 0L),
            outcomeUnknown = json.optBoolean("outcome_unknown", false),
        )
    }

    fun encodeBootstrapConfig(config: PrivilegedBootstrapConfig): String =
        JSONObject()
            .put("token", config.token)
            .put("socket_name", config.socketName)
            .put("expected_client_uid", config.expectedClientUid)
            .put("parent_pid", config.parentPid)
            .put("idle_timeout_ms", config.idleTimeoutMs)
            .put("allow_loopback_fallback", config.allowLoopbackFallback)
            .toString()

    fun decodeBootstrapConfig(rawJson: String): PrivilegedBootstrapConfig {
        val json = JSONObject(rawJson.trim())
        return PrivilegedBootstrapConfig(
            token = json.getString("token"),
            socketName = json.optString("socket_name", ""),
            expectedClientUid = json.optInt("expected_client_uid", -1),
            parentPid = json.optInt("parent_pid", -1),
            idleTimeoutMs = json.optLong("idle_timeout_ms", PrivilegedBootstrapConfig.DEFAULT_IDLE_TIMEOUT_MS),
            allowLoopbackFallback = json.optBoolean("allow_loopback_fallback", true),
        )
    }

    fun formatReadyLine(info: PrivilegedReadyInfo): String =
        READY_PREFIX + JSONObject()
            .put("uid", info.uid)
            .put("pid", info.pid)
            .put("tier", info.tier.wireName)
            .put("transport", info.transport)
            .put("socket_name", info.socketName)
            .put("tcp_port", info.tcpPort)
            .toString()

    fun parseReadyLine(line: String): PrivilegedReadyInfo? {
        val idx = line.indexOf(READY_PREFIX)
        if (idx < 0) return null
        val json = runCatching { JSONObject(line.substring(idx + READY_PREFIX.length).trim()) }.getOrNull()
            ?: return null
        val uid = json.optInt("uid", -1)
        val tier = PrivilegedTier.fromWireName(json.optString("tier", ""))
            ?: PrivilegedTier.fromUid(uid)
            ?: return null
        return PrivilegedReadyInfo(
            uid = uid,
            pid = json.optInt("pid", -1),
            tier = tier,
            transport = json.optString("transport", ""),
            socketName = json.optString("socket_name", ""),
            tcpPort = json.optInt("tcp_port", -1),
        )
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    private const val HEX_CHARS = "0123456789abcdef"
}
