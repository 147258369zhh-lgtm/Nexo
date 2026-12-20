package io.github.mangi.nexo.agent.connector

import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

enum class CloudDriveProvider { DRIVE_115, DRIVE_123 }

/** Credentials are caller-owned. Keep them out of logs, command results, and plaintext storage. */
class CloudDriveToken(
    val provider: CloudDriveProvider,
    val accessToken: String,
    val expiresAt: Instant,
) {
    init { require(accessToken.isHeaderToken()) { "Invalid cloud drive access token" } }
    override fun toString(): String = "CloudDriveToken(provider=$provider, expiresAt=$expiresAt)"
}

data class CloudDriveEntry(val id: String, val name: String, val isFolder: Boolean, val sizeBytes: Long?)

/** A non-null cursor can follow an empty page (e.g. when all returned 123 items were trashed). */
data class CloudDrivePage(val entries: List<CloudDriveEntry>, val nextCursor: String?)

interface CloudDriveReadOnly {
    val provider: CloudDriveProvider

    /** null cursor starts at the first page; reuse subsequent cursors only for this folder/provider. */
    suspend fun listFolder(
        token: CloudDriveToken,
        folderId: String = "0",
        cursor: String? = null,
        pageSize: Int = 50,
    ): CloudDrivePage
}

class CloudDriveProtocolException(
    val kind: Kind,
    val httpStatus: Int? = null,
    val providerCode: Long? = null,
) : IOException("Cloud drive $kind" + (httpStatus?.let { " (HTTP $it)" } ?: "")) {
    enum class Kind { NETWORK, TIMEOUT, AUTHORIZATION, RATE_LIMITED, HTTP, PROVIDER_REJECTED, MALFORMED_RESPONSE }
}

// Dedicated client: no cookies, login fallback, logging interceptors, redirect or implicit auth retry.
val cloudDriveHttpClient: OkHttpClient by lazy {
    NexoHttpClient.forScope(TailscaleTrafficScope.CONNECTORS).newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS)
        .build()
}

private const val maxCloudDriveResponseBytes = 4L * 1024 * 1024

suspend fun OkHttpClient.cloudDriveJson(request: Request): JSONObject = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    val controllerBinding = RunExecutionScope.current()?.registerCancel(call::cancel)
    fun finish() { controllerBinding?.close() }
    cont.invokeOnCancellation {
        call.cancel()
        finish()
    }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            finish()
            if (cont.isActive) cont.resumeWithException(cloudDriveIoError(e))
        }

        override fun onResponse(call: Call, response: Response) {
            val parsed = try {
                response.use {
                    if (!it.isSuccessful) {
                        throw CloudDriveProtocolException(
                            when (it.code) {
                                401, 403 -> CloudDriveProtocolException.Kind.AUTHORIZATION
                                429 -> CloudDriveProtocolException.Kind.RATE_LIMITED
                                else -> CloudDriveProtocolException.Kind.HTTP
                            }, httpStatus = it.code,
                        )
                    }
                    val source = it.body.source()
                    if (source.request(maxCloudDriveResponseBytes + 1)) malformedCloudDriveResponse()
                    val tokener = JSONTokener(source.readUtf8())
                    val obj = tokener.nextValue() as? JSONObject ?: malformedCloudDriveResponse()
                    if (tokener.nextClean() != '\u0000') malformedCloudDriveResponse()
                    obj
                }
            } catch (e: CloudDriveProtocolException) {
                finish()
                if (cont.isActive) cont.resumeWithException(e)
                return
            } catch (e: IOException) {
                finish()
                if (cont.isActive) cont.resumeWithException(cloudDriveIoError(e))
                return
            } catch (_: JSONException) {
                finish()
                if (cont.isActive) cont.resumeWithException(CloudDriveProtocolException(CloudDriveProtocolException.Kind.MALFORMED_RESPONSE))
                return
            }
            finish()
            if (cont.isActive) cont.resume(parsed)
        }
    })
}

private fun cloudDriveIoError(e: IOException) = CloudDriveProtocolException(
    if (e is InterruptedIOException) CloudDriveProtocolException.Kind.TIMEOUT else CloudDriveProtocolException.Kind.NETWORK,
)

fun malformedCloudDriveResponse(): Nothing =
    throw CloudDriveProtocolException(CloudDriveProtocolException.Kind.MALFORMED_RESPONSE)

fun JSONObject.driveString(key: String): String =
    (opt(key) as? String)?.takeIf(String::isNotBlank) ?: malformedCloudDriveResponse()

fun JSONObject.driveLongOrNull(key: String): Long? = when (val raw = opt(key)) {
    null, JSONObject.NULL -> null
    is Number, is String -> raw.toString().toLongOrNull() ?: malformedCloudDriveResponse()
    else -> malformedCloudDriveResponse()
}

fun JSONObject.driveLong(key: String): Long = driveLongOrNull(key) ?: malformedCloudDriveResponse()
fun JSONObject.driveObject(key: String): JSONObject = optJSONObject(key) ?: malformedCloudDriveResponse()
fun JSONObject.driveArray(key: String): JSONArray = optJSONArray(key) ?: malformedCloudDriveResponse()
fun JSONArray.driveObject(index: Int): JSONObject = optJSONObject(index) ?: malformedCloudDriveResponse()

fun JSONObject.driveId(key: String): String = when (val raw = opt(key)) {
    is String, is Int, is Long -> raw.toString().takeIf { it.isDriveId() } ?: malformedCloudDriveResponse()
    else -> malformedCloudDriveResponse()
}

fun String.isDriveId(): Boolean = length in 1..32 && all { it in '0'..'9' }
fun String.isHeaderToken(): Boolean = length in 1..8192 && all { it in '!'..'~' }

fun newCloudDriveToken(provider: CloudDriveProvider, accessToken: String, expiresAt: Instant): CloudDriveToken {
    if (!accessToken.isHeaderToken()) malformedCloudDriveResponse()
    return CloudDriveToken(provider, accessToken, expiresAt)
}

fun CloudDriveToken.bearer(expected: CloudDriveProvider, now: Instant): String {
    require(provider == expected) { "Cloud drive token belongs to another provider" }
    if (!expiresAt.isAfter(now)) throw CloudDriveProtocolException(CloudDriveProtocolException.Kind.AUTHORIZATION)
    return "Bearer $accessToken"
}
