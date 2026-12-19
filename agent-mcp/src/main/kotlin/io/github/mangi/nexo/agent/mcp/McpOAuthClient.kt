package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpProtocolMode
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Challenge
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

const val MCP_OAUTH_ATTEMPT_AGE_MILLIS = 10 * 60 * 1000L
const val NEXO_MCP_OAUTH_REDIRECT_URI = "io.github.nexo.app://oauth/mcp"

/** Trusted configuration for a Nexo client pre-registered at this exact issuer. */
data class McpOAuthRegistration(
    val issuer: String,
    val clientId: String,
    val redirectUri: String = NEXO_MCP_OAUTH_REDIRECT_URI,
    val clientSecret: String? = null,
) {
    override fun toString(): String = "McpOAuthRegistration(issuer=$issuer, clientId=$clientId, redirectUri=$redirectUri)"
}

data class McpOAuthBinding(
    val resource: String,
    val issuer: String,
    val clientId: String,
    val redirectUri: String,
    val tokenEndpoint: HttpUrl,
    val clientSecret: String? = null,
) {
    override fun toString(): String = "McpOAuthBinding(resource=$resource, issuer=$issuer, clientId=$clientId, redirectUri=$redirectUri, tokenEndpoint=$tokenEndpoint)"
}

class McpOAuthProvider(
    val binding: McpOAuthBinding,
    val authorizationEndpoint: HttpUrl,
    val defaultScopes: List<String>,
    val requiresIssuerInCallback: Boolean,
)

/** Never log the URL or verifier. Only the encrypted, short-lived Android handoff may persist them. */
class McpOAuthAttempt internal constructor(
    val authorizationUrl: HttpUrl,
    val provider: McpOAuthProvider,
    internal val state: String,
    internal val verifier: String,
    internal val scopes: List<String>,
    internal val startedAtMillis: Long,
) {
    internal val consumed = AtomicBoolean(false)
}

// Deliberately not a data class: its generated toString/copy would expose token material.
class McpOAuthCredential(
    val binding: McpOAuthBinding,
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtMillis: Long?,
    val scopes: List<String>,
) {
    val canRefresh: Boolean get() = refreshToken != null

    /** The caller must send this only to the exact MCP endpoint and disable redirects. */
    fun bearerAuthorization(resourceUrl: String, nowMillis: Long = System.currentTimeMillis()): String? =
        if (runCatching { mcpOAuthResource(resourceUrl) }.getOrNull() == binding.resource &&
            (expiresAtMillis == null || nowMillis < expiresAtMillis)) "Bearer $accessToken" else null
}

enum class McpOAuthError {
    INVALID_CONFIGURATION, METADATA_UNAVAILABLE, RESOURCE_MISMATCH, ISSUER_MISMATCH, UNSUPPORTED_PROVIDER,
    UNSAFE_DESTINATION, NETWORK, INVALID_CALLBACK, EXPIRED_ATTEMPT, USED_ATTEMPT, AUTHORIZATION_DENIED,
    ATTEMPT_IN_PROGRESS, REGISTRATION_REJECTED, TOKEN_REJECTED, INVALID_TOKEN_RESPONSE, REAUTHORIZATION_REQUIRED, BINDING_MISMATCH, RESOURCE_VERIFICATION_FAILED, STORE_UNAVAILABLE,
}

// Never include callback URIs, token response bodies, or underlying I/O exception messages.
class McpOAuthException(val reason: McpOAuthError) : IllegalStateException("MCP OAuth: ${reason.name}")

/** Authorization-code flow for preregistered and dynamically registered public clients. */
class McpOAuthClient(
    private val transport: McpOAuthTransport = McpOAuthHttpsTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Read the resource's own Bearer challenge. Neither probe carries application credentials. */
    suspend fun probe(resourceUrl: String, protocolMode: String = McpProtocolMode.AUTO): List<Challenge> {
        val url = mcpOAuthHttpsUrl(mcpOAuthResource(resourceUrl))
        val response = if (protocolMode == McpProtocolMode.LEGACY) {
            probe(url, legacy = true)
        } else {
            val modern = probe(url, legacy = false)
            if (protocolMode == McpProtocolMode.AUTO && (modern.status == 400 || modern.status == 404 || modern.status == 405 || modern.status == 415 || modern.status == 422)) {
                probe(url, legacy = true)
            } else modern
        }
        if (response.status == 401) return response.challenges
        if (response.status == 404 || response.status == 405) {
            val sseProbe = transport.execute(Request.Builder().url(url)
                .header("Accept", "text/event-stream")
                .tag(McpOAuthProbe::class.java, McpOAuthProbe)
                .get().build())
            if (sseProbe.status == 401) return sseProbe.challenges
        }
        return emptyList()
    }

    private suspend fun probe(url: HttpUrl, legacy: Boolean): McpOAuthResponse {
        val version = if (legacy) McpProtocolMode.LEGACY else McpProtocolMode.LATEST
        val method = if (legacy) "initialize" else "tools/list"
        val clientInfo = """{"name":"Nexo","version":"1"}"""
        val params = if (legacy) {
            """{"protocolVersion":"$version","capabilities":{},"clientInfo":$clientInfo}"""
        } else {
            """{"_meta":{"io.modelcontextprotocol/protocolVersion":"$version","io.modelcontextprotocol/clientInfo":$clientInfo,"io.modelcontextprotocol/clientCapabilities":{}}}"""
        }
        val body = """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""
        return transport.execute(Request.Builder().url(url).header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", version).header("Mcp-Method", method)
            .tag(McpOAuthProbe::class.java, McpOAuthProbe)
            .post(body.toRequestBody("application/json".toMediaType())).build())
    }

    /** Use only challenges from the configured resource's own 401 (OkHttp Response.challenges()). */
    suspend fun discover(
        resourceUrl: String,
        registration: McpOAuthRegistration,
        wwwAuthenticate: List<Challenge> = emptyList(),
    ): McpOAuthProvider = discoverProvider(resourceUrl, registration, null, wwwAuthenticate)

    suspend fun discoverAndRegister(
        resourceUrl: String,
        loopbackRedirect: String,
        wwwAuthenticate: List<Challenge>,
    ): McpOAuthProvider = discoverProvider(resourceUrl, null, loopbackRedirect, wwwAuthenticate)

    private suspend fun discoverProvider(
        resourceUrl: String,
        suppliedRegistration: McpOAuthRegistration?,
        loopbackRedirect: String?,
        wwwAuthenticate: List<Challenge>,
    ): McpOAuthProvider {
        val resource = mcpOAuthResource(resourceUrl)
        val resourceAddress = mcpOAuthHttpsUrl(resource)
        suppliedRegistration?.let(::validateMcpOAuthRegistration)

        val challenges = wwwAuthenticate.filter { it.scheme.equals("Bearer", ignoreCase = true) }
        val advertised = challenges.mapNotNull { it.authParams["resource_metadata"] }.distinct()
        val challengeScopes = challenges.mapNotNull { it.authParams["scope"] }.distinct()
        oauthCheck(advertised.size <= 1 && challengeScopes.size <= 1, McpOAuthError.INVALID_CONFIGURATION)
        val resourceCandidates = advertised.singleOrNull()?.let { listOf(mcpOAuthHttpsUrl(it)) } ?: listOf(
            resourceAddress.wellKnown("oauth-protected-resource"),
            resourceAddress.wellKnown("oauth-protected-resource", includePath = false),
        ).distinct()
        val resourceMetadata = metadata(resourceCandidates)
        val advertisedResource = resourceMetadata.oauthString("resource")
        oauthCheck(
            advertisedResource == resource || advertisedResource?.removeSuffix("/") == resource.removeSuffix("/"),
            McpOAuthError.RESOURCE_MISMATCH,
        )
        val advertisedIssuers = resourceMetadata.oauthStrings("authorization_servers").orEmpty().distinct()
        val issuerId = suppliedRegistration?.issuer ?: advertisedIssuers.singleOrNull()
            ?: throw McpOAuthException(McpOAuthError.UNSUPPORTED_PROVIDER)
        oauthCheck(issuerId in advertisedIssuers, McpOAuthError.ISSUER_MISMATCH)
        val issuer = mcpOAuthHttpsUrl(issuerId).also { it.requirePublicOAuthHost() }
        oauthCheck(issuer.query == null, McpOAuthError.INVALID_CONFIGURATION)
        oauthCheck(resourceMetadata.oauthStrings("bearer_methods_supported")?.contains("header") != false,
            McpOAuthError.UNSUPPORTED_PROVIDER)
        val scopes = challengeScopes.singleOrNull()?.let(::parseScopes)
            ?: validateScopes(resourceMetadata.oauthStrings("scopes_supported").orEmpty())

        val issuerCandidates = buildList {
            val path = issuer.encodedPath.removeSuffix("/")
            val lookup = issuer.newBuilder().encodedPath(path.ifEmpty { "/" }).build()
            add(lookup.wellKnown("oauth-authorization-server"))
            add(lookup.wellKnown("openid-configuration"))
            if (path.isNotEmpty()) {
                add(issuer.newBuilder().encodedPath(path + "/.well-known/openid-configuration").build())
            }
        }
        val authMetadata = metadata(issuerCandidates)
        oauthCheck(authMetadata.oauthString("issuer") == issuerId, McpOAuthError.ISSUER_MISMATCH)
        val authMethods = authMetadata.oauthStrings("token_endpoint_auth_methods_supported")
        val hasClientSecret = !suppliedRegistration?.clientSecret.isNullOrBlank()
        val authMethodSupported = if (hasClientSecret) {
            authMethods == null || "client_secret_post" in authMethods || "client_secret_basic" in authMethods || "none" in authMethods
        } else {
            authMethods?.contains("none") != false
        }
        oauthCheck(authMetadata.oauthStrings("code_challenge_methods_supported")?.contains("S256") == true &&
            authMetadata.oauthStrings("response_types_supported")?.contains("code") != false &&
            authMetadata.oauthStrings("grant_types_supported")?.contains("authorization_code") != false &&
            authMethodSupported,
            McpOAuthError.UNSUPPORTED_PROVIDER)
        val authorization = mcpOAuthHttpsUrl(authMetadata.oauthString("authorization_endpoint").orEmpty()).also { it.requirePublicOAuthHost() }
        val token = mcpOAuthHttpsUrl(authMetadata.oauthString("token_endpoint").orEmpty()).also { it.requirePublicOAuthHost() }
        oauthCheck(authorization.queryParameterNames.none { it in authorizationParameters } &&
            token.queryParameterNames.none { it in tokenParameters }, McpOAuthError.INVALID_CONFIGURATION)
        val issuerParameter = authMetadata["authorization_response_iss_parameter_supported"]
        val requireIssuer = if (issuerParameter == null) false else {
            (issuerParameter as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
        }
        val registration = suppliedRegistration ?: registerPublicClient(authMetadata, issuerId, checkNotNull(loopbackRedirect))
        // Verify RFC 9207 iss when the provider advertises it (or always when present in callback);
        // do not reject pre-registered/domestic providers that omit iss.
        return McpOAuthProvider(McpOAuthBinding(resource, registration.issuer, registration.clientId,
            registration.redirectUri, token, registration.clientSecret?.takeIf(String::isNotBlank)),
            authorization, scopes, requireIssuer)
    }

    private suspend fun registerPublicClient(metadata: JsonObject, issuer: String, redirect: String): McpOAuthRegistration {
        validateRedirect(redirect)
        val uri = URI(redirect)
        oauthCheck(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port > 0,
            McpOAuthError.INVALID_CONFIGURATION)
        val endpoint = metadata.oauthString("registration_endpoint")
            ?: throw McpOAuthException(McpOAuthError.UNSUPPORTED_PROVIDER)
        val register = mcpOAuthHttpsUrl(endpoint).also { it.requirePublicOAuthHost() }
        val data = JsonObject(mapOf(
            "client_name" to JsonPrimitive("Nexo"),
            "software_id" to JsonPrimitive("io.github.zhh_lgtm.nexo"),
            "application_type" to JsonPrimitive("native"),
            "redirect_uris" to JsonArray(listOf(JsonPrimitive(redirect))),
            "token_endpoint_auth_method" to JsonPrimitive("none"),
            "grant_types" to JsonArray(listOf(JsonPrimitive("authorization_code"), JsonPrimitive("refresh_token"))),
            "response_types" to JsonArray(listOf(JsonPrimitive("code"))),
        ))
        val response = transport.execute(Request.Builder().url(register).tag(McpOAuthRegistrationRequest::class.java,
            McpOAuthRegistrationRequest).header("Accept", "application/json")
            .post(data.toString().toRequestBody("application/json".toMediaType())).build())
        oauthCheck(response.status in setOf(200, 201), McpOAuthError.REGISTRATION_REJECTED)
        val registered = parseOAuthJson(response.body.orEmpty())
        oauthCheck(registered.oauthString("token_endpoint_auth_method")?.let { it == "none" } != false &&
            registered.oauthStrings("redirect_uris")?.contains(redirect) != false,
            McpOAuthError.REGISTRATION_REJECTED)
        val clientId = registered.oauthString("client_id") ?: throw McpOAuthException(McpOAuthError.REGISTRATION_REJECTED)
        return McpOAuthRegistration(issuer, clientId, redirect).also(::validateMcpOAuthRegistration)
    }

    fun begin(provider: McpOAuthProvider, scopes: List<String> = provider.defaultScopes): McpOAuthAttempt {
        val requested = validateScopes(scopes)
        val verifier = randomValue()
        val state = randomValue()
        val challenge = oauthBase64(sha256(verifier.toByteArray(Charsets.US_ASCII)))
        val binding = provider.binding
        val url = provider.authorizationEndpoint.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", binding.clientId)
            .addQueryParameter("redirect_uri", binding.redirectUri)
            .addQueryParameter("resource", binding.resource)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            .apply { if (requested.isNotEmpty()) addQueryParameter("scope", requested.joinToString(" ")) }
            .build()
        return McpOAuthAttempt(url, provider, state, verifier, requested, clock())
    }

    suspend fun complete(attempt: McpOAuthAttempt, callbackUri: String): McpOAuthCredential {
        val code = callbackCode(attempt, callbackUri)
        val binding = attempt.provider.binding
        oauthCheck(attempt.consumed.compareAndSet(false, true), McpOAuthError.USED_ATTEMPT)
        oauthCheck(code != null, McpOAuthError.AUTHORIZATION_DENIED)
        return exchange(binding, FormBody.Builder()
            .add("grant_type", "authorization_code").add("code", checkNotNull(code))
            .add("redirect_uri", binding.redirectUri).add("code_verifier", attempt.verifier), attempt.scopes)
    }

    fun remainingLifetime(attempt: McpOAuthAttempt): Long {
        val age = clock() - attempt.startedAtMillis
        oauthCheck(age in 0..MCP_OAUTH_ATTEMPT_AGE_MILLIS, McpOAuthError.EXPIRED_ATTEMPT)
        return MCP_OAUTH_ATTEMPT_AGE_MILLIS - age
    }

    /** Validate a delivered callback before assigning it the one in-flight exchange slot. */
    fun callbackCode(attempt: McpOAuthAttempt, callbackUri: String): String? {
        remainingLifetime(attempt)
        val binding = attempt.provider.binding
        oauthCheck(callbackUri.length <= MAX_CALLBACK_LENGTH && callbackUri.substringBefore('?') == binding.redirectUri,
            McpOAuthError.INVALID_CALLBACK)
        val uri = parseOAuthUri(callbackUri, McpOAuthError.INVALID_CALLBACK)
        oauthCheck(uri.rawFragment == null && uri.rawQuery != null, McpOAuthError.INVALID_CALLBACK)
        val query = callbackParameters(checkNotNull(uri.rawQuery))
        val returnedState = query["state"] ?: throw McpOAuthException(McpOAuthError.INVALID_CALLBACK)
        oauthCheck(MessageDigest.isEqual(attempt.state.toByteArray(), returnedState.toByteArray()), McpOAuthError.INVALID_CALLBACK)
        if (attempt.provider.requiresIssuerInCallback || "iss" in query) {
            oauthCheck(query["iss"] == binding.issuer, McpOAuthError.ISSUER_MISMATCH)
        }
        val code = query["code"]
        val hasError = "error" in query
        val hasCode = "code" in query
        oauthCheck(hasError.xor(hasCode) && (hasError || validOpaque(code)), McpOAuthError.INVALID_CALLBACK)
        return code
    }

    /** Serialize refreshes per saved server/account and persist the replacement before reusing it. */
    suspend fun refresh(provider: McpOAuthProvider, credential: McpOAuthCredential): McpOAuthCredential {
        oauthCheck(provider.binding == credential.binding, McpOAuthError.BINDING_MISMATCH)
        val oldToken = credential.refreshToken ?: throw McpOAuthException(McpOAuthError.REAUTHORIZATION_REQUIRED)
        // RFC 6749 §6: servers MAY omit refresh_token (or return a non-rotating token) on refresh.
        // Replace it when a new non-blank refresh_token is issued; otherwise preserve the stored token.
        return exchange(
            binding = provider.binding,
            form = FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", oldToken),
            fallbackScopes = credential.scopes,
            fallbackRefreshToken = oldToken,
        )
    }

    private suspend fun exchange(
        binding: McpOAuthBinding,
        form: FormBody.Builder,
        fallbackScopes: List<String>,
        fallbackRefreshToken: String? = null,
    ): McpOAuthCredential {
        form.add("client_id", binding.clientId).add("resource", binding.resource)
        binding.clientSecret?.takeIf(String::isNotBlank)?.let { form.add("client_secret", it) }
        val request = Request.Builder().url(binding.tokenEndpoint).header("Accept", "application/json")
            .header("Cache-Control", "no-store").post(form.build()).build()
        val response = transport.execute(request)
        if (response.status != 200) {
            val invalidGrant = response.status == 400 && runCatching {
                response.body?.let(::parseOAuthJson)?.oauthString("error") == "invalid_grant"
            }.getOrDefault(false)
            throw McpOAuthException(if (invalidGrant) McpOAuthError.REAUTHORIZATION_REQUIRED else McpOAuthError.TOKEN_REJECTED)
        }
        return try {
            val json = parseOAuthJson(response.body.orEmpty())
            oauthCheck(json.oauthString("token_type").equals("Bearer", ignoreCase = true), McpOAuthError.INVALID_TOKEN_RESPONSE)
            val expiresAt = json["expires_in"]?.let {
                val seconds = (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
                    ?: throw McpOAuthException(McpOAuthError.INVALID_TOKEN_RESPONSE)
                oauthCheck(seconds >= 0, McpOAuthError.INVALID_TOKEN_RESPONSE)
                Math.addExact(clock(), Math.multiplyExact(seconds, 1000L))
            }
            val returnedRefresh = json.oauthNullableString("refresh_token")
            val resolvedRefresh = if (returnedRefresh.isNullOrBlank()) fallbackRefreshToken else returnedRefresh
            oauthCredential(binding, json.oauthString("access_token"), resolvedRefresh, expiresAt,
                json.oauthString("scope")?.let(::parseScopes) ?: fallbackScopes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw McpOAuthException(McpOAuthError.INVALID_TOKEN_RESPONSE)
        }
    }

    private suspend fun metadata(candidates: List<HttpUrl>): JsonObject {
        for (url in candidates) {
            val response = transport.execute(Request.Builder().url(url).header("Accept", "application/json").build())
            if (response.status == 404 || response.status == 410) continue
            oauthCheck(response.status == 200, McpOAuthError.METADATA_UNAVAILABLE)
            return parseOAuthJson(response.body.orEmpty())
        }
        throw McpOAuthException(McpOAuthError.METADATA_UNAVAILABLE)
    }

    private fun randomValue() = oauthBase64(ByteArray(32).also(random::nextBytes))

    private companion object {
        val random = SecureRandom()
        const val MAX_CALLBACK_LENGTH = 16_384
        val authorizationParameters = setOf("response_type", "client_id", "redirect_uri", "resource", "code_challenge",
            "code_challenge_method", "state", "scope", "response_mode", "request", "request_uri", "client_secret", "access_token")
        val tokenParameters = setOf("grant_type", "code", "redirect_uri", "code_verifier", "refresh_token", "client_id",
            "client_secret", "resource", "scope", "access_token", "client_assertion", "client_assertion_type")
    }
}

fun oauthCheck(condition: Boolean, reason: McpOAuthError) {
    if (!condition) throw McpOAuthException(reason)
}

private fun parseOAuthUri(value: String, error: McpOAuthError): URI = try {
    URI(value)
} catch (_: Exception) {
    throw McpOAuthException(error)
}

fun mcpOAuthHttpsUrl(value: String): HttpUrl {
    oauthCheck(value.length in 1..4096, McpOAuthError.INVALID_CONFIGURATION)
    val uri = parseOAuthUri(value, McpOAuthError.INVALID_CONFIGURATION)
    val url = value.toHttpUrlOrNull()
    oauthCheck(url?.isHttps == true && uri.host != null && uri.rawUserInfo == null && uri.rawFragment == null &&
        (uri.rawPath.ifEmpty { "/" } == url.encodedPath), McpOAuthError.INVALID_CONFIGURATION)
    return checkNotNull(url)
}

fun mcpOAuthResource(value: String): String {
    val parsed = mcpOAuthHttpsUrl(value)
    // Preserve a configured slash; do not add one to an origin-only resource indicator.
    val raw = URI(value)
    val origin = parsed.newBuilder().encodedPath("/").query(null).build().toString().dropLast(1)
    return origin + raw.rawPath + (raw.rawQuery?.let { "?$it" } ?: "")
}

fun validateMcpOAuthRegistration(registration: McpOAuthRegistration): HttpUrl {
    val issuer = mcpOAuthHttpsUrl(registration.issuer).also { it.requirePublicOAuthHost() }
    oauthCheck(issuer.query == null && registration.clientId.length in 1..1024 &&
        registration.clientId.trim() == registration.clientId && registration.clientId.all { it in ' '..'~' },
        McpOAuthError.INVALID_CONFIGURATION)
    registration.clientSecret?.let { secret ->
        oauthCheck(secret.length in 1..4096 && secret.trim() == secret && secret.all { it in ' '..'~' },
            McpOAuthError.INVALID_CONFIGURATION)
    }
    validateRedirect(registration.redirectUri)
    return issuer
}

private fun validateRedirect(redirect: String) {
    // Explicit Nexo Android compatibility extension; strict MCP deployments require HTTPS or loopback.
    if (redirect == NEXO_MCP_OAUTH_REDIRECT_URI) return
    val uri = parseOAuthUri(redirect, McpOAuthError.INVALID_CONFIGURATION)
    val url = redirect.toHttpUrlOrNull()
    oauthCheck(redirect.length in 1..4096 && url != null && uri.host != null && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && uri.rawPath.isNotEmpty() && uri.rawPath == url.encodedPath &&
        (url.isHttps || url.host == "127.0.0.1" || url.host == "::1"), McpOAuthError.INVALID_CONFIGURATION)
}

private fun callbackParameters(rawQuery: String): Map<String, String> = buildMap {
    for (part in rawQuery.split('&')) {
        val separator = part.indexOf('=')
        oauthCheck(separator > 0, McpOAuthError.INVALID_CALLBACK)
        val key = URLDecoder.decode(part.substring(0, separator), Charsets.UTF_8.name())
        val value = URLDecoder.decode(part.substring(separator + 1), Charsets.UTF_8.name())
        oauthCheck(key.isNotEmpty() && key !in this, McpOAuthError.INVALID_CALLBACK)
        put(key, value)
    }
}

private fun HttpUrl.wellKnown(name: String, includePath: Boolean = true): HttpUrl = newBuilder().query(null)
    .encodedPath("/.well-known/$name" + if (includePath && encodedPath != "/") encodedPath else "").build()

internal fun parseOAuthJson(value: String): JsonObject = try {
    Json.parseToJsonElement(value) as JsonObject
} catch (_: Exception) {
    throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
}

internal fun JsonObject.oauthString(key: String): String? = this[key]?.let {
    (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
}

private fun JsonObject.oauthNullableString(key: String): String? = this[key]?.let { element ->
    if (element is JsonNull) null
    else (element as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
}

private fun JsonObject.oauthStrings(key: String): List<String>? = this[key]?.let {
    (it as? JsonArray)?.map { item ->
        (item as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            ?: throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
    } ?: throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
}

internal fun parseScopes(value: String) = validateScopes(value.split(' '))
private fun validateScopes(values: List<String>): List<String> {
    oauthCheck(values.size <= 128 && values.sumOf { it.length } <= 4096 && values.all { scope ->
        scope.isNotEmpty() && scope.all { it == '!' || it in '#'..'[' || it in ']'..'~' }
    }, McpOAuthError.INVALID_CONFIGURATION)
    return values.distinct()
}

fun oauthCredential(binding: McpOAuthBinding, access: String?, refresh: String?, expires: Long?, scopes: List<String>): McpOAuthCredential {
    oauthCheck(access != null && access.length in 1..8192 && bearerPattern.matches(access) &&
        (refresh == null || validOpaque(refresh)), McpOAuthError.INVALID_TOKEN_RESPONSE)
    return McpOAuthCredential(binding, checkNotNull(access), refresh, expires, scopes)
}

private val bearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")
private fun validOpaque(value: String?) = value != null && value.length in 1..8192 &&
    value.isNotBlank() && value.all { it in ' '..'~' }
fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
fun oauthBase64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
