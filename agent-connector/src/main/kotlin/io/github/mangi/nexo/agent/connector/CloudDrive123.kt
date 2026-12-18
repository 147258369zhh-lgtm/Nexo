package io.github.mangi.nexo.agent.connector

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** 123 Open Platform using caller-supplied credentials. Never ship a shared client secret. */
class CloudDrive123(
    private val http: OkHttpClient = cloudDriveHttpClient,
    private val now: () -> Instant = Instant::now,
) : CloudDriveReadOnly {
    override val provider = CloudDriveProvider.DRIVE_123

    /** Reuse the returned token until expiry; issue a new exchange explicitly when needed. */
    suspend fun exchangeCredentials(clientId: String, clientSecret: String): CloudDriveToken {
        require(clientId.isNotBlank() && clientSecret.isNotBlank()) { "123 client ID and secret are required" }
        val json = JSONObject().put("clientID", clientId).put("clientSecret", clientSecret)
        val request = Request.Builder().url(tokenUrl123).header("Platform", "open_platform")
            .post(json.toString().toRequestBody(jsonMedia123)).build()
        val data = http.cloudDriveJson(request).data123()
        val expiresAt = try {
            OffsetDateTime.parse(data.driveString("expiredAt")).toInstant()
        } catch (_: DateTimeParseException) {
            malformedCloudDriveResponse()
        }
        if (!expiresAt.isAfter(now())) malformedCloudDriveResponse()
        return newCloudDriveToken(provider, data.driveString("accessToken"), expiresAt)
    }

    override suspend fun listFolder(token: CloudDriveToken, folderId: String, cursor: String?, pageSize: Int): CloudDrivePage {
        require(folderId.isDriveId() && folderId.toLongOrNull() != null) { "Invalid 123 folder ID" }
        require(cursor == null || cursor.isDriveId() && cursor.toLongOrNull() != null) { "Invalid 123 page cursor" }
        require(pageSize in 1..100) { "Invalid 123 page size" }
        val url = listUrl123.newBuilder().addQueryParameter("parentFileId", folderId)
            .addQueryParameter("limit", pageSize.toString()).apply { cursor?.let { addQueryParameter("lastFileId", it) } }.build()
        val data = http.cloudDriveJson(Request.Builder().url(url).header("Platform", "open_platform")
            .header("Content-Type", "application/json")
            .header("Authorization", token.bearer(provider, now())).build()).data123()
        val next = data.driveLong("lastFileId")
        if (next < -1L || (next >= 0 && next == cursor?.toLongOrNull())) malformedCloudDriveResponse()
        val rows = data.driveArray("fileList")
        if (rows.length() > pageSize) malformedCloudDriveResponse()
        val entries = (0 until rows.length()).mapNotNull { index ->
            val file = rows.driveObject(index)
            when (file.driveLong("trashed")) { 1L -> return@mapNotNull null; 0L -> Unit; else -> malformedCloudDriveResponse() }
            val folder = when (file.driveLong("type")) { 0L -> false; 1L -> true; else -> malformedCloudDriveResponse() }
            val bytes = if (folder) null else {
                file.driveLong("size").takeIf { it >= 0 } ?: malformedCloudDriveResponse()
            }
            CloudDriveEntry(file.driveId("fileId"), file.driveString("filename"), folder, bytes)
        }
        return CloudDrivePage(entries, next.toString().takeIf { next != -1L })
    }
}

private val tokenUrl123 = "https://open-api.123pan.com/api/v1/access_token".toHttpUrl()
private val listUrl123 = "https://open-api.123pan.com/api/v2/file/list".toHttpUrl()
private val jsonMedia123 = "application/json".toMediaType()

private fun JSONObject.data123(): JSONObject {
    val code = driveLong("code")
    if (code != 0L) {
        val kind = when (code) {
            401L, 403L -> CloudDriveProtocolException.Kind.AUTHORIZATION
            429L -> CloudDriveProtocolException.Kind.RATE_LIMITED
            else -> CloudDriveProtocolException.Kind.PROVIDER_REJECTED
        }
        throw CloudDriveProtocolException(kind, providerCode = code)
    }
    return driveObject("data")
}
