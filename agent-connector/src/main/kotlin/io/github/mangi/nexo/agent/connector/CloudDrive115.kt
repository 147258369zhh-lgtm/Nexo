package io.github.mangi.nexo.agent.connector

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** 115 Open Platform, using only a caller-supplied, authorized app ID. */
class CloudDrive115(
    private val http: OkHttpClient = cloudDriveHttpClient,
    private val now: () -> Instant = Instant::now,
) : CloudDriveReadOnly {
    override val provider = CloudDriveProvider.DRIVE_115

    /** Keep this object in memory. Render qrPayload locally; do not send it to a QR service. */
    class QrAttempt constructor(
        val qrPayload: String,
        val uid: String,
        val time: Long,
        val sign: String,
        val verifier: String,
    ) {
        override fun toString(): String = "CloudDrive115.QrAttempt(redacted)"
    }

    sealed interface QrProgress {
        data object AwaitingScan : QrProgress
        data object AwaitingConfirmation : QrProgress
        data object Expired : QrProgress
        data object Cancelled : QrProgress
        data object Invalidated : QrProgress
        class Confirmed constructor(val attempt: QrAttempt) : QrProgress
    }

    class Authorization constructor(val token: CloudDriveToken, val refreshToken: String) {
        override fun toString(): String = "CloudDrive115.Authorization(redacted)"
    }

    suspend fun beginAuthorization(appId: String): QrAttempt {
        require(appId.isDriveId() && appId.any { it != '0' }) { "115 requires an authorized numeric app ID" }
        val verifier = base64Url115.encodeToString(ByteArray(32).also(secureRandom115::nextBytes))
        val request = Request.Builder().url(deviceCode115).post(FormBody.Builder()
            .add("client_id", appId)
            .add("code_challenge", pkceChallenge115(verifier))
            .add("code_challenge_method", "sha256")
            .build()).build()
        val data = http.cloudDriveJson(request).require115Success().driveObject("data")
        val time = data.driveLong("time").takeIf { it >= 0 } ?: malformedCloudDriveResponse()
        return QrAttempt(data.driveString("qrcode"), data.driveString("uid"), time, data.driveString("sign"), verifier)
    }

    /** One provider long poll, not an automatic loop. TIMEOUT is retryable by the caller. */
    suspend fun pollAuthorization(attempt: QrAttempt): QrProgress {
        val url = qrStatus115.newBuilder().addQueryParameter("uid", attempt.uid)
            .addQueryParameter("time", attempt.time.toString()).addQueryParameter("sign", attempt.sign).build()
        val result = http.cloudDriveJson(Request.Builder().url(url).build())
        if (!result.state115()) return QrProgress.Invalidated
        result.require115Success()
        val data = result.opt("data")
        if (data == null || data == JSONObject.NULL) return QrProgress.AwaitingScan
        if (data !is JSONObject) malformedCloudDriveResponse()
        return when (data.driveLongOrNull("status")) {
            null, 0L -> QrProgress.AwaitingScan
            1L -> QrProgress.AwaitingConfirmation
            2L -> QrProgress.Confirmed(attempt)
            -1L -> QrProgress.Expired
            -2L -> QrProgress.Cancelled
            else -> malformedCloudDriveResponse()
        }
    }

    suspend fun finishAuthorization(confirmed: QrProgress.Confirmed): Authorization {
        val attempt = confirmed.attempt
        val request = Request.Builder().url(deviceToken115).post(FormBody.Builder()
            .add("uid", attempt.uid).add("code_verifier", attempt.verifier).build()).build()
        return exchange(request)
    }

    /** Rotate the existing provider grant; no app switch, additional scope, or cookie fallback. */
    suspend fun refreshAuthorization(current: Authorization): Authorization {
        require(current.token.provider == provider && current.refreshToken.isHeaderToken())
        val request = Request.Builder().url(refreshToken115).post(FormBody.Builder()
            .add("refresh_token", current.refreshToken).build()).build()
        return exchange(request)
    }

    private suspend fun exchange(request: Request): Authorization {
        val data = http.cloudDriveJson(request).require115Success().driveObject("data")
        val expiresIn = data.driveLong("expires_in").takeIf { it in 1..31_536_000 } ?: malformedCloudDriveResponse()
        val refresh = data.driveString("refresh_token").takeIf(String::isHeaderToken) ?: malformedCloudDriveResponse()
        return Authorization(newCloudDriveToken(provider, data.driveString("access_token"), now().plusSeconds(expiresIn)), refresh)
    }

    /** Perform a read with at most one refresh, persisting any rotated grant before retrying. */
    suspend fun listAuthorizedFolder(
        authorization: Authorization,
        folderId: String = "0",
        cursor: String? = null,
        persist: suspend (Authorization) -> Unit,
    ): CloudDrivePage {
        require(authorization.token.provider == provider)
        validateListRequest(folderId, cursor, pageSize = 50)
        val token = authorization.token
        if (token.expiresAt.isAfter(now())) {
            try {
                return listFolder(token, folderId, cursor)
            } catch (e: CloudDriveProtocolException) {
                val locallyExpired = e.kind == CloudDriveProtocolException.Kind.AUTHORIZATION &&
                    e.httpStatus == null && e.providerCode == null && !token.expiresAt.isAfter(now())
                if (!locallyExpired && e.httpStatus != 401 && e.providerCode != invalidAccessToken115) throw e
            }
        }
        // Once started, finish this bounded exchange and write even if the browsing job is cancelled.
        // Cancelling after the request reaches 115 could otherwise lose a single-use rotated token.
        currentCoroutineContext().ensureActive()
        val updated = withContext(NonCancellable) { refreshAuthorization(authorization).also { persist(it) } }
        currentCoroutineContext().ensureActive()
        return listFolder(updated.token, folderId, cursor)
    }

    override suspend fun listFolder(token: CloudDriveToken, folderId: String, cursor: String?, pageSize: Int): CloudDrivePage {
        val start = validateListRequest(folderId, cursor, pageSize)
        val url = fileList115.newBuilder().addQueryParameter("cid", folderId)
            .addQueryParameter("offset", start.toString()).addQueryParameter("limit", pageSize.toString())
            .addQueryParameter("cur", "1").addQueryParameter("show_dir", "1").build()
        val result = http.cloudDriveJson(Request.Builder().url(url)
            .header("Authorization", token.bearer(provider, now())).build()).require115Success()
        val rows = result.driveArray("data")
        val responseOffset = result.driveLongOrNull("offset")
        if (rows.length() > pageSize || (responseOffset != null && responseOffset != start)) malformedCloudDriveResponse()
        val entries = List(rows.length()) { index ->
            val file = rows.driveObject(index)
            val folder = when (file.driveLong("fc")) { 0L -> true; 1L -> false; else -> malformedCloudDriveResponse() }
            val bytes = if (folder) null else file.driveLongOrNull("fs")?.also { if (it < 0) malformedCloudDriveResponse() }
            CloudDriveEntry(file.driveId("fid"), file.driveString("fn"), folder, bytes)
        }
        val total = result.driveLong("count").takeIf { it >= 0 } ?: malformedCloudDriveResponse()
        val next = start + entries.size
        if (entries.isEmpty() && start < total) malformedCloudDriveResponse()
        return CloudDrivePage(entries, next.toString().takeIf { next < total })
    }
}

private fun validateListRequest(folderId: String, cursor: String?, pageSize: Int): Long {
    require(folderId.isDriveId()) { "Invalid 115 folder ID" }
    require(pageSize in 1..1150) { "Invalid 115 page size" }
    if (cursor == null) return 0L
    val offset = cursor.toLongOrNull()
    require(cursor.isDriveId() && offset != null && offset <= Long.MAX_VALUE - pageSize) { "Invalid 115 page cursor" }
    return offset
}

// Refresh only for this explicit invalid-access-token error, not all provider 401-prefixed codes.
private const val invalidAccessToken115 = 40140125L
private val deviceCode115 = "https://passportapi.115.com/open/authDeviceCode".toHttpUrl()
private val qrStatus115 = "https://qrcodeapi.115.com/get/status/".toHttpUrl()
private val deviceToken115 = "https://passportapi.115.com/open/deviceCodeToToken".toHttpUrl()
private val refreshToken115 = "https://passportapi.115.com/open/refreshToken".toHttpUrl()
private val fileList115 = "https://proapi.115.com/open/ufile/files".toHttpUrl()
private val secureRandom115 by lazy { SecureRandom() }
private val base64Url115 = Base64.getUrlEncoder().withoutPadding()

// Match the OpenList 115 SDK wire encoding: sha256 + standard padded Base64.
fun pkceChallenge115(verifier: String): String = Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
)

private fun JSONObject.state115(): Boolean = when (val state = opt("state")) {
    true -> true
    false -> false
    is Number, is String -> when (state.toString()) { "1" -> true; "0" -> false; else -> malformedCloudDriveResponse() }
    else -> malformedCloudDriveResponse()
}

private fun JSONObject.require115Success(): JSONObject {
    val ok = state115()
    val code = driveLongOrNull("code")?.takeUnless { it == 0L } ?: driveLongOrNull("errno")
    if (!ok || (code != null && code != 0L)) {
        val kind = when {
            code == 40140117L -> CloudDriveProtocolException.Kind.RATE_LIMITED
            code == 99L || code?.toString()?.startsWith("401") == true -> CloudDriveProtocolException.Kind.AUTHORIZATION
            else -> CloudDriveProtocolException.Kind.PROVIDER_REJECTED
        }
        throw CloudDriveProtocolException(kind, providerCode = code)
    }
    return this
}
